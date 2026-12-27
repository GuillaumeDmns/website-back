package com.gdamiens.website.it;

import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.StopTimetableRow;
import com.gdamiens.website.repository.NetworkRepository.TimetableRow;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.support.MiniGtfs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Network data read from the imported GTFS: stops, lines, branches, timetables, search, Vélib */
class NetworkIT extends IntegrationTest {

    @Autowired
    private NetworkRepository networkRepository;

    private Api user;

    @BeforeEach
    void signIn() {
        user = guest();
    }

    @Test
    void findsStopAreasAroundAPosition() {
        JsonNode nearby = user.get("/api/v2/nearby?lat=48.8584&lon=2.3470&radius=500").json();

        assertThat(names(nearby)).containsExactly("Châtelet", "Les Halles");
        assertThat(nearby.path(0).path("distance").asInt()).isZero();
        assertThat(nearby.path(0).path("lines").values().stream().map(line -> line.path("name").asString()))
            .containsExactly("1", "A", "38", "N11");
        // At most 2 km: Gare de Lyon (2.4 km) stays out
        assertThat(names(user.get("/api/v2/nearby?lat=48.8584&lon=2.3470&radius=5000").json())).containsExactly("Châtelet", "Les Halles");
        assertThat(user.get("/api/v2/nearby?lat=48.8584&lon=2.3470&radius=500&limit=1").json()).hasSize(1);
        // A limit above 200 is brought back to it, not refused
        assertThat(user.get("/api/v2/nearby?lat=48.8584&lon=2.3470&radius=500&limit=1000").json()).hasSize(2);
    }

    @Test
    void findsTheStopAreasInsideABox() {
        // The part of the town a map shows: Nation (further east) and Gare Saint-Lazare (further north) stay out
        JsonNode box = user.get("/api/v2/stops?minLat=48.84&minLon=2.34&maxLat=48.87&maxLon=2.38").json();

        // The closest to its center first, with their lines, no distance
        assertThat(names(box)).containsExactly("Châtelet", "Les Halles", "Gare de Lyon");
        assertThat(box.path(0).path("lines").values().stream().map(line -> line.path("name").asString()))
            .containsExactly("1", "A", "38", "N11");
        assertThat(box.path(0).has("distance")).isFalse();
        // More than the limit: those closest to its center
        assertThat(names(user.get("/api/v2/stops?minLat=48.84&minLon=2.34&maxLat=48.87&maxLon=2.38&limit=1").json()))
            .containsExactly("Châtelet");

        // Upside down, or wider than a part of the town
        assertThat(user.get("/api/v2/stops?minLat=48.87&minLon=2.34&maxLat=48.84&maxLon=2.38").status()).isEqualTo(400);
        assertThat(user.get("/api/v2/stops?minLat=48.0&minLon=2.0&maxLat=49.0&maxLon=3.0").status()).isEqualTo(400);
        assertThat(user.get("/api/v2/stops?minLat=NaN&minLon=2.34&maxLat=48.87&maxLon=2.38").status()).isEqualTo(400);
    }

    @Test
    void drawsTheGuidedLinesOfTheWholeNetwork() {
        JsonNode lines = user.get("/api/v2/line-paths").json();

        // Metro first, no bus (nor the RER A's replacement buses, which wear its badge)
        assertThat(lines.values().stream().map(entry -> entry.path("line").path("name").asString())).containsExactly("1", "A");
        assertThat(lines.path(1).path("line").path("mode").asString()).isEqualTo("RER");
        // From IDFM's traces (MiniTraces): the stretch both lines run on once each, side by side (the metro on the left of
        // its way), turned away from the middle of Paris; each way and every branch drawn once, joined where they meet,
        // the express trains' bends left out, nothing of the section not open yet beyond Fontenay
        assertThat(paths(lines.path(0))).containsExactly("IDFM:70001 > IDFM:70003 at -0.5");
        assertThat(paths(lines.path(1))).containsExactlyInAnyOrder(
            "IDFM:70001 > IDFM:70003 at 0.5",
            "IDFM:70003 > IDFM:70004 at 0.0",
            "IDFM:70004 > IDFM:70005 at 0.0",
            "IDFM:70004 > IDFM:70006 at 0.0");
    }

    /** A line's paths as the stop areas they run between, and their offsets */
    static List<String> paths(JsonNode line) {
        List<String> paths = new java.util.ArrayList<>();
        for (int i = 0; i < line.path("paths").size(); i++) {
            List<String> ends = ends(line.path("paths").path(i));
            paths.add(ends.getFirst() + " > " + ends.getLast() + " at " + line.path("offsets").path(i).asDouble());
        }
        return paths;
    }

    @Test
    void listsTheStationsOfTheWholeNetwork() {
        JsonNode stations = user.get("/api/v2/stations").json();

        // The stop areas of the metro and the RER, by id, not those of the buses alone (Les Halles, Gare Saint-Lazare…)
        assertThat(names(stations))
            .containsExactly("Châtelet", "Gare de Lyon", "Nation", "Vincennes", "Fontenay-sous-Bois", "Joinville-le-Pont");
        // With their guided lines only: Châtelet's buses (and the RER A's replacement buses) left out
        JsonNode chatelet = stations.values().stream().filter(station -> station.path("id").asString().equals(MiniGtfs.CHATELET))
            .findFirst().orElseThrow();
        assertThat(chatelet.path("lines").values().stream().map(line -> line.path("name").asString())).containsExactly("1", "A");
        assertThat(chatelet.has("distance")).isFalse();
    }

    @Test
    void drawsTheBusLinesOfABoxCutToIt() {
        // Around Châtelet and Gare de Lyon
        JsonNode lines = user.get("/api/v2/line-paths/bus?minLat=48.84&minLon=2.34&maxLat=48.87&maxLon=2.38").json();

        assertThat(lines.values().stream().map(entry -> entry.path("line").path("name").asString())).containsExactly("38", "N11");
        // Cut to the box: the N11 stops at its edge on its way to Nation
        lines.values().forEach(entry -> entry.path("paths").values().forEach(path -> path.values().forEach(point -> {
            assertThat(point.path(0).asDouble()).isBetween(2.34 - 1e-6, 2.38 + 1e-6);
            assertThat(point.path(1).asDouble()).isBetween(48.84 - 1e-6, 48.87 + 1e-6);
        })));

        // Wider than a few streets, or upside down
        assertThat(user.get("/api/v2/line-paths/bus?minLat=48.8&minLon=2.3&maxLat=48.95&maxLon=2.38").status()).isEqualTo(400);
        assertThat(user.get("/api/v2/line-paths/bus?minLat=48.87&minLon=2.34&maxLat=48.84&maxLon=2.38").status()).isEqualTo(400);
    }

    /** The stop areas at both ends of a path, within 50 m */
    private static List<String> ends(JsonNode path) {
        return List.of(path.path(0), path.path(path.size() - 1)).stream()
            .map(point -> MiniGtfs.STOP_AREAS.values().stream()
                .filter(stop -> Math.abs(stop.lat() - point.path(1).asDouble()) < 0.0005 && Math.abs(stop.lon() - point.path(0).asDouble()) < 0.0005)
                .map(MiniGtfs.Stop::id)
                .findFirst().orElse("?"))
            .toList();
    }

    @Test
    void refusesInvalidPositions() {
        assertThat(user.get("/api/v2/nearby?lat=100&lon=2.3").status()).isEqualTo(400);
        Api.Response notANumber = user.get("/api/v2/nearby?lat=abc&lon=2.3");
        assertThat(notANumber.status()).isEqualTo(400);
        assertThat(notANumber.header("Content-Type")).startsWith("application/problem+json");
        assertThat(user.get("/api/v2/nearby?lat=48.85").status()).isEqualTo(400);
        // "NaN" is a number for the parser, and neither above nor below any bound
        assertThat(user.get("/api/v2/nearby?lat=NaN&lon=2.3").status()).isEqualTo(400);
        assertThat(user.get("/api/v2/places/reverse?lat=NaN&lon=NaN").status()).isEqualTo(400);
        assertThat(user.get("/api/v2/bikes/nearby?lat=48.85&lon=Infinity").status()).isEqualTo(400);
    }

    @Test
    void describesAStopArea() {
        JsonNode stop = user.get("/api/v2/stops/IDFM:70001").json();

        assertThat(stop.path("name").asString()).isEqualTo("Châtelet");
        assertThat(stop.path("quays")).hasSize(3);
        assertThat(stop.path("quays").values().stream().filter(quay -> "A".equals(quay.path("platformCode").asString(null))))
            .singleElement().satisfies(quay -> assertThat(quay.path("lineIds").values().stream().map(JsonNode::asString))
                .containsExactly("C01742"));
        // Its quays don't all have step-free boarding
        assertThat(stop.path("wheelchairBoarding").asInt()).isZero();
        assertThat(stop.path("connections")).singleElement().satisfies(connection -> {
            assertThat(connection.path("id").asString()).isEqualTo("IDFM:70007");
            assertThat(connection.path("minTransferSeconds").asInt()).isEqualTo(240);
            // What one finds there: its lines (none run at Les Halles in the tests' GTFS)
            assertThat(connection.path("lines").isArray()).isTrue();
        });
    }

    @Test
    void namesTheStopsOfALineAfterTheirQuays() {
        JsonNode branch = user.get("/api/v2/lines/" + MiniGtfs.BUS_341).json().path("directions").path(0).path("branches").path(0);

        // Two quays of a stop area in a row: each its own name, the stop area's id for both
        assertThat(branch.path("stops").values().stream().map(stop -> stop.path("name").asString())).containsExactly(
            "Péreire Levallois", "Péreire Levallois", "Charles de Gaulle - Étoile - Wagram", "Charles de Gaulle - Étoile - Carnot");
        assertThat(branch.path("stops").path(3).path("id").asString()).isEqualTo(MiniGtfs.ETOILE);
        // The destination stays the stop area's name
        assertThat(branch.path("headsign").asString()).isEqualTo("Charles de Gaulle - Étoile");
    }

    @Test
    void listsTheWaysOutOfAStation() {
        JsonNode entrances = user.get("/api/v2/stops/IDFM:70003").json().path("entrances");

        // By number as on the signs, then the unnumbered one
        assertThat(entrances.values().stream().map(entrance -> entrance.path("code").asString(null))).containsExactly("2", "10", null);
        assertThat(entrances.path(0).path("name").asString()).isEqualTo("av. du Trône");
        assertThat(entrances.path(0).path("wheelchairBoarding").asInt()).isEqualTo(1);
        assertThat(entrances.path(0).path("lat").asDouble()).isCloseTo(48.8484 - 0.0005, within(0.00001));
        assertThat(entrances.path(2).has("code")).isFalse();
        // A stop without entrances in the GTFS: none
        assertThat(user.get("/api/v2/stops/IDFM:70001").json().path("entrances")).isEmpty();
    }

    @Test
    void answersNotFoundForUnknownIds() {
        Api.Response stop = user.get("/api/v2/stops/IDFM:99999");
        assertThat(stop.status()).isEqualTo(404);
        assertThat(stop.json().path("detail").asString()).isEqualTo("Stop area IDFM:99999 not found");

        assertThat(user.get("/api/v2/lines/C99999").status()).isEqualTo(404);
        assertThat(user.get("/api/v2/lines/C99999/vehicles").status()).isEqualTo(404);
        assertThat(user.get("/api/v2/stops/IDFM:99999/timetable?lineId=C01371").status()).isEqualTo(404);
    }

    @Test
    void groupsTheRerAIntoDirectionsAndBranches() {
        JsonNode line = user.get("/api/v2/lines/C01742").json();

        assertThat(line.path("line").path("mode").asString()).isEqualTo("RER");
        JsonNode directions = line.path("directions");
        assertThat(directions).hasSize(2);

        // Eastbound: the express trains merged into the Fontenay branch, then the Joinville one
        JsonNode east = directions.path(0).path("branches");
        assertThat(east).hasSize(2);
        assertThat(stopNames(east.path(0))).containsExactly("Châtelet", "Gare de Lyon", "Nation", "Vincennes", "Fontenay-sous-Bois");
        assertThat(east.path(0).path("headsign").asString()).isEqualTo("Fontenay-sous-Bois");
        assertThat(east.path(0).path("tripCount").asInt()).isEqualTo(84 + 21);
        assertThat(stopNames(east.path(1))).containsExactly("Châtelet", "Gare de Lyon", "Nation", "Vincennes", "Joinville-le-Pont");
        assertThat(east.path(0).path("shape").size()).isGreaterThan(2);

        // Westbound trains, also in GTFS direction 0, are oriented the other way
        assertThat(directions.path(1).path("directionId").asInt()).isEqualTo(1);
        assertThat(stopNames(directions.path(1).path("branches").path(0)))
            .containsExactly("Fontenay-sous-Bois", "Vincennes", "Nation", "Gare de Lyon", "Châtelet");
    }

    @Test
    void listsTheDayTimetableOfALine() {
        JsonNode timetable = user.get("/api/v2/stops/IDFM:70001/timetable?lineId=C01742&date=2026-10-12").json();

        assertThat(timetable.path("date").asString()).isEqualTo("2026-10-12");
        // Trains from Châtelet only go east: those ending there are arrivals
        assertThat(timetable.path("directions")).singleElement().satisfies(direction -> {
            assertThat(direction.path("name").asString()).isEqualTo("Fontenay-sous-Bois / Joinville-le-Pont");
            assertThat(direction.path("departures")).hasSize(84 + 42 + 21);
            assertThat(Instant.parse(direction.path("departures").path(0).path("time").asString()))
                .isEqualTo(Instant.parse("2026-10-12T03:00:00Z"));
            // The last ones leave after midnight, on the same service day
            assertThat(Instant.parse(direction.path("departures").path(84 + 42 + 20).path("time").asString()))
                .isAfter(Instant.parse("2026-10-12T22:00:00Z"));
        });
    }

    @Test
    void listsAWholeServiceDayOnRequest() {
        String url = "/api/v2/stops/" + MiniGtfs.FAUBOURG_DE_L_ARCHE + "/timetable?lineId=" + MiniGtfs.BUS_178 + "&date=";

        // The GTFS day, what the apps already published ask for: from the end of the night before, 0:49 on the next one
        assertThat(times(user.get(url + "2026-10-12").json())).hasSize(39)
            .startsWith(Instant.parse("2026-10-11T22:20:00Z"), Instant.parse("2026-10-11T22:49:00Z"), Instant.parse("2026-10-12T04:00:00Z"))
            .endsWith(Instant.parse("2026-10-12T21:30:00Z"), Instant.parse("2026-10-12T22:20:00Z"));

        // The service day: from 6:00 to 0:49, the 0:20 of both calendars once
        JsonNode sheet = user.get(url + "2026-10-12&serviceDay=true").json();
        assertThat(sheet.path("date").asString()).isEqualTo("2026-10-12");
        assertThat(sheet.path("directions").path(0).path("name").asString()).isEqualTo("Gabriel Péri");
        assertThat(times(sheet)).hasSize(38)
            .startsWith(Instant.parse("2026-10-12T04:00:00Z"))
            .endsWith(Instant.parse("2026-10-12T21:30:00Z"), Instant.parse("2026-10-12T22:20:00Z"), Instant.parse("2026-10-12T22:49:00Z"));
        assertThat(times(user.get(url + "2026-10-13&serviceDay=true").json())).startsWith(Instant.parse("2026-10-13T04:00:00Z"));

        // As the service hours say it
        JsonNode hours = user.get("/api/v2/stops/" + MiniGtfs.FAUBOURG_DE_L_ARCHE + "/service-hours?date=2026-10-12").json();
        assertThat(Instant.parse(hours.path("lines").path(0).path("directions").path(0).path("last").asString()))
            .isEqualTo(times(sheet).getLast());
    }

    @Test
    void keepsANightBusOnOneSheet() {
        JsonNode sheet = user.get("/api/v2/stops/IDFM:70001/timetable?lineId=" + MiniGtfs.NOCTILIEN_11 + "&date=2026-10-12&serviceDay=true").json();

        assertThat(times(sheet)).hasSize(6)
            .startsWith(Instant.parse("2026-10-12T22:30:00Z")).endsWith(Instant.parse("2026-10-13T03:30:00Z"));
    }

    private static List<Instant> times(JsonNode timetable) {
        assertThat(timetable.path("directions")).hasSize(1);
        return timetable.path("directions").path(0).path("departures").values().stream()
            .map(departure -> Instant.parse(departure.path("time").asString())).toList();
    }

    @Test
    void readsTheTimetablesOfAStopAtOnceAsOneByOne() {
        LocalDate date = LocalDate.of(2026, 10, 12);
        Map<LocalDate, Map<String, List<TimetableRow>>> atOnce = networkRepository.findTimetables("IDFM:70001", date, 2).stream()
            .collect(Collectors.groupingBy(StopTimetableRow::date,
                Collectors.groupingBy(StopTimetableRow::routeId, Collectors.mapping(StopTimetableRow::row, Collectors.toList()))));

        assertThat(atOnce).containsOnlyKeys(date, date.plusDays(1));
        atOnce.forEach((day, routes) -> {
            assertThat(routes).containsKeys("IDFM:C01371", "IDFM:C01742");
            routes.forEach((routeId, rows) -> assertThat(rows)
                .containsExactlyInAnyOrderElementsOf(networkRepository.findTimetable("IDFM:70001", routeId, day))
                .extracting(TimetableRow::departureSeconds).isSorted());
        });
    }

    @Test
    void tellsTheServiceHoursOfTheLinesOfAStop() {
        JsonNode hours = user.get("/api/v2/stops/IDFM:70001/service-hours?date=2026-10-12").json();

        assertThat(hours.path("date").asString()).isEqualTo("2026-10-12");
        assertThat(hours.path("stop").path("name").asString()).isEqualTo("Châtelet");
        assertThat(hours.path("lines").values().stream().map(line -> line.path("line").path("name").asString()))
            .containsExactly("1", "A", "38", "N11");

        // Métro 1: towards Nation only (trains from Nation end there), every 10 min from 5:00 to 1:50
        JsonNode metro = hours.path("lines").path(0).path("directions");
        assertThat(metro).singleElement().satisfies(direction -> {
            assertThat(direction.path("name").asString()).isEqualTo("Nation");
            assertThat(direction.has("at")).isFalse();
            assertThat(direction.has("direction")).isFalse();
            assertThat(Instant.parse(direction.path("first").asString())).isEqualTo(Instant.parse("2026-10-12T03:00:00Z"));
            assertThat(Instant.parse(direction.path("last").asString())).isEqualTo(Instant.parse("2026-10-12T23:50:00Z"));
            assertThat(direction.path("frequencies").values().stream().map(frequency -> frequency.path("period").asString()))
                .containsExactly("EARLY_MORNING", "MORNING_PEAK", "DAYTIME", "EVENING_PEAK", "EVENING", "NIGHT");
            JsonNode peak = direction.path("frequencies").path(1);
            assertThat(peak.path("departures").asInt()).isEqualTo(18);
            assertThat(peak.path("minMinutes").asInt()).isEqualTo(10);
            assertThat(peak.path("maxMinutes").asInt()).isEqualTo(10);
        });
        // The Noctilien only runs after midnight, on the same service day
        assertThat(hours.path("lines").path(3).path("directions").path(0).path("frequencies").values().stream()
            .map(frequency -> frequency.path("period").asString())).containsExactly("NIGHT");
    }

    @Test
    void tellsTheServiceHoursOfEachDirectionOfALine() {
        JsonNode hours = user.get("/api/v2/lines/C01742/service-hours?date=2026-10-12").json();

        assertThat(hours.path("line").path("name").asString()).isEqualTo("A");
        JsonNode directions = hours.path("directions");
        assertThat(directions).hasSize(2);
        // Eastbound: at Châtelet, where every train boards (as at Nation, further)
        assertThat(directions.path(0).path("name").asString()).isEqualTo("Fontenay-sous-Bois / Joinville-le-Pont");
        assertThat(directions.path(0).path("direction").asInt()).isZero();
        assertThat(directions.path(0).path("at").path("id").asString()).isEqualTo("IDFM:70001");
        assertThat(Instant.parse(directions.path(0).path("first").asString())).isEqualTo(Instant.parse("2026-10-12T03:00:00Z"));
        assertThat(Instant.parse(directions.path(0).path("last").asString())).isEqualTo(Instant.parse("2026-10-12T23:45:00Z"));
        // Westbound: from Fontenay
        assertThat(directions.path(1).path("direction").asInt()).isEqualTo(1);
        assertThat(directions.path(1).path("at").path("name").asString()).isEqualTo("Fontenay-sous-Bois");
        assertThat(Instant.parse(directions.path(1).path("first").asString())).isEqualTo(Instant.parse("2026-10-12T03:10:00Z"));

        assertThat(user.get("/api/v2/lines/C99999/service-hours").status()).isEqualTo(404);
        assertThat(user.get("/api/v2/stops/IDFM:99999/service-hours").status()).isEqualTo(404);
        // Nothing on a day without service
        assertThat(user.get("/api/v2/lines/C01742/service-hours?date=2099-12-25").json().path("directions")).isEmpty();
    }

    @Test
    void searchesLinesStopsAndAddressesWithoutNavitia() {
        JsonNode result = user.get("/api/v2/search?q=Chatelet&lat=48.8512&lon=2.3456").json();

        assertThat(result.path("lines")).isEmpty();
        JsonNode places = result.path("places");
        // The stop area from the GTFS (with its town), then the Géoplateforme's addresses and OpenStreetMap's places in turn
        assertThat(places.values().stream().map(place -> place.path("type").asString()))
            .containsExactly("STOP_AREA", "ADDRESS", "POI", "ADDRESS", "POI", "POI", "POI");
        assertThat(places.path(0).path("id").asString()).isEqualTo("IDFM:70001");
        assertThat(places.path(0).path("name").asString()).isEqualTo("Châtelet (Paris 1er)");
        assertThat(places.path(0).path("lines")).hasSize(4);
        assertThat(places.path(0).has("address")).isFalse();
        assertThat(places.path(1).path("name").asString()).isEqualTo("8 Rue de Rivoli 75004 Paris");
        assertThat(places.path(2).path("id").asString()).isEqualTo("osm:N1345636994");
        assertThat(places.path(2).path("name").asString()).isEqualTo("Fnac (Paris 1er)");
        assertThat(places.path(2).path("address").asString()).isEqualTo("1-7 Rue Pierre Lescot");
        assertThat(places.path(2).path("category").asString()).isEqualTo("electronics");
        assertThat(EXTERNAL.requests("/geoplateforme/search")).singleElement().satisfies(request -> {
            assertThat(request.param("q")).isEqualTo("chatelet");
            assertThat(request.param("index")).isEqualTo("address,poi");
            assertThat(request.param("autocomplete")).isEqualTo("1");
            // The area only
            assertThat(request.param("lat")).isEqualTo("48.85");
            assertThat(request.param("lon")).isEqualTo("2.35");
        });
        assertThat(EXTERNAL.requests("/photon/api")).singleElement().satisfies(request -> {
            assertThat(request.param("q")).isEqualTo("chatelet");
            assertThat(request.param("lang")).isEqualTo("fr");
            // Île-de-France only, around the area
            assertThat(request.param("bbox")).isEqualTo("1.4,48.1,3.6,49.25");
            assertThat(request.param("lat")).isEqualTo("48.85");
            assertThat(request.param("lon")).isEqualTo("2.35");
            // A public instance asks to be told who calls
            assertThat(request.header("User-Agent")).isEqualTo("guillaumedamiens.com mobility app");
        });
        assertThat(EXTERNAL.requests("/prim/v2/navitia/places")).isEmpty();

        assertThat(user.get("/api/v2/search?q=rer%20a").json().path("lines").values().stream().map(line -> line.path("id").asString()))
            .containsExactly("C01742");
        assertThat(user.get("/api/v2/search?q=%20%20").json().path("places")).isEmpty();
    }

    @Test
    void neverSendsALongTextToTheSearchServices() {
        assertThat(user.get("/api/v2/search?q=" + "q".repeat(5000)).status()).isEqualTo(200);

        assertThat(EXTERNAL.requests("/geoplateforme/search")).singleElement().satisfies(request -> assertThat(request.param("q")).hasSize(100));
        assertThat(EXTERNAL.requests("/photon/api")).singleElement().satisfies(request -> assertThat(request.param("q")).hasSize(100));
        assertThat(EXTERNAL.requests("/prim/v2/navitia/places")).isEmpty();
    }

    @Test
    void findsStopsWithTyposAndTowns() {
        assertThat(user.get("/api/v2/search?q=fontenai").json().path("places").path(0).path("name").asString())
            // The town is already in the name
            .isEqualTo("Fontenay-sous-Bois");
        assertThat(user.get("/api/v2/search?q=gare%20lyon").json().path("places").path(0).path("id").asString()).isEqualTo("IDFM:70002");
    }

    @Test
    void findsTheClosestPlacesOfAKind() {
        JsonNode places = user.get("/api/v2/search?q=Pharmacies&lat=48.8581&lon=2.3459").json().path("places");

        // The closest first, before the stops
        assertThat(places.values().stream().map(place -> place.path("name").asString()))
            .startsWith("Pharmacie Lafayette des Halles (Paris 1er)", "Pharmacie Rivoli - Saint Jacques (Paris 4e)");
        assertThat(places.path(1).path("address").asString()).isEqualTo("18 Rue Saint-Martin");
        assertThat(places.path(1).path("category").asString()).isEqualTo("pharmacy");
        assertThat(EXTERNAL.requests("/photon/reverse")).singleElement().satisfies(request -> {
            assertThat(request.params("osm_tag")).containsExactly("amenity:pharmacy");
            assertThat(request.param("radius")).isEqualTo("2.0");
            // The area only (about 200 m)
            assertThat(request.param("lat")).isEqualTo("48.858");
            assertThat(request.param("lon")).isEqualTo("2.346");
        });
        assertThat(EXTERNAL.requests("/photon/api")).isEmpty();
    }

    @Test
    void keepsTheGeoplateformePlacesWhenPhotonIsDown() {
        EXTERNAL.on("/photon/api", Response.status(503));

        // From an area of its own: answers are cached per text and area
        JsonNode places = user.get("/api/v2/search?q=tour%20eiffel&lat=48.8584&lon=2.2945").json().path("places");

        assertThat(places.values().stream().map(place -> place.path("name").asString()))
            .contains("Tour Eiffel (Paris 7e)", "8 Rue de Rivoli 75004 Paris").doesNotContain("Fnac (Paris 1er)");
        assertThat(EXTERNAL.requests("/photon/api")).hasSize(1);
        assertThat(EXTERNAL.requests("/prim/v2/navitia/places")).isEmpty();
    }

    @Test
    void asksNavitiaWhenTheGeoplateformeIsDown() {
        EXTERNAL.on("/geoplateforme/search", Response.status(503));

        // From an area of its own: answers are cached per text and area, and other tests look for Nation too
        JsonNode places = user.get("/api/v2/search?q=nation&lat=48.8484&lon=2.3959").json().path("places");

        assertThat(places.path(0).path("id").asString()).isEqualTo("IDFM:70003");
        assertThat(places.values().stream().map(place -> place.path("name").asString())).contains("10 Rue de Rivoli (Paris)");
        assertThat(EXTERNAL.requests("/prim/v2/navitia/places")).singleElement()
            .satisfies(request -> assertThat(request.params("type[]")).containsExactly("address", "poi"));
    }

    @Test
    void searchesLinesAndStopsWhenEverythingElseIsDown() {
        EXTERNAL.on("/geoplateforme/search", Response.status(503));
        EXTERNAL.on("/photon/api", Response.status(503));
        EXTERNAL.on("/prim/v2/navitia/places", Response.status(503));

        JsonNode result = user.get("/api/v2/search?q=n11").json();

        assertThat(result.path("lines").values().stream().map(line -> line.path("mode").asString())).containsExactly("NOCTILIEN");
        assertThat(result.path("places")).isEmpty();
    }

    @Test
    void namesAPositionAfterItsAddress() {
        JsonNode place = user.get("/api/v2/places/reverse?lat=48.85841&lon=2.34702").json();

        assertThat(place.path("type").asString()).isEqualTo("ADDRESS");
        assertThat(place.path("name").asString()).isEqualTo("2 Rue Jean Lantier 75001 Paris");
        assertThat(place.path("lat").asDouble()).isEqualTo(48.8584);

        EXTERNAL.on("/geoplateforme/reverse", Response.json("{\"type\": \"FeatureCollection\", \"features\": []}"));
        assertThat(user.get("/api/v2/places/reverse?lat=48.9&lon=2.5").status()).isEqualTo(404);
    }

    @Test
    void listsVelibStations() {
        JsonNode nearby = user.get("/api/v2/bikes/nearby?lat=48.8584&lon=2.3470&radius=2000").json();
        assertThat(nearby).singleElement().satisfies(station -> {
            assertThat(station.path("name").asString()).isEqualTo("Châtelet - Rivoli");
            assertThat(station.path("mechanical").asInt()).isEqualTo(5);
            assertThat(station.path("electric").asInt()).isEqualTo(3);
            assertThat(station.path("distance").asInt()).isBetween(50, 150);
        });

        JsonNode inBox = user.get("/api/v2/bikes/stations?minLat=48.80&minLon=2.30&maxLat=48.90&maxLon=2.50").json();
        // The station not installed is left out
        assertThat(names(inBox)).containsExactlyInAnyOrder("Châtelet - Rivoli", "Gare de Lyon - Diderot");
    }

    private static List<String> names(JsonNode array) {
        return array.values().stream().map(item -> item.path("name").asString()).toList();
    }

    private static List<String> stopNames(JsonNode branch) {
        return names(branch.path("stops"));
    }
}
