package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.client.DisruptionsClient;
import com.gdamiens.website.client.ElevatorClient;
import com.gdamiens.website.controller.object.v2.Disruption;
import com.gdamiens.website.controller.object.v2.Disruption.Category;
import com.gdamiens.website.controller.object.v2.Disruption.Section;
import com.gdamiens.website.controller.object.v2.Disruption.Severity;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.LineTraffic;
import com.gdamiens.website.controller.object.v2.StopAreaDetail;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.support.Fixtures;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrafficServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-10T10:00:00Z");

    /** The GTFS of the tests: bus quay of Châtelet, stop area names */
    private static final TrafficService.StopLookup STOPS = new TrafficService.StopLookup() {
        @Override
        public Map<String, String> stopAreasOfQuays(Collection<String> quayIds) {
            return Map.of("IDFM:1003", "IDFM:70001");
        }

        @Override
        public Map<String, String> names(Collection<String> stopAreaIds) {
            return Map.of("IDFM:70001", "Châtelet");
        }

        @Override
        public Optional<Set<String>> between(String lineId, String fromId, String toId) {
            return Optional.empty();
        }
    };

    /** A RER A of 5 stations in a row (W, V, F, X, Y), its quays the stations' numbers */
    private static final LineDetail RER_A = new LineDetail(new LineSummary("C01742", "A", "A", TransportMode.RER, "E2231A", "FFFFFF"),
        List.of(new LineDirection(0, List.of(new LineBranch("Y", 10, List.of(station(1), station(2), station(3), station(4), station(5)),
            List.of())))));

    private static StopRef station(int n) {
        return new StopRef("IDFM:7000" + n, "S" + n, 48.8, 2.3);
    }

    private static final TrafficService.StopLookup RER_A_STOPS = new TrafficService.StopLookup() {
        @Override
        public Map<String, String> stopAreasOfQuays(Collection<String> quayIds) {
            Map<String, String> stopAreas = new java.util.HashMap<>();
            quayIds.forEach(quay -> stopAreas.put(quay, "IDFM:7000" + quay.substring(quay.length() - 1)));
            return stopAreas;
        }

        @Override
        public Map<String, String> names(Collection<String> stopAreaIds) {
            return Map.of();
        }

        @Override
        public Optional<Set<String>> between(String lineId, String fromId, String toId) {
            return TrafficService.stopsBetween(RER_A, fromId, toId);
        }

        @Override
        public Optional<Set<String>> betweenNamed(String lineId, String fromName, String toName) {
            return TrafficService.stopsBetweenNamed(RER_A, fromName, toName);
        }
    };

    /** A blocking disruption of the RER A citing its 5 stations, cut [from] → [to] (none: no section) */
    private static tools.jackson.databind.JsonNode rerACut(String... sections) {
        return rerACut("BLOQUANTE", "RER A : interruptions et perturbations", true, sections);
    }

    /** A disruption of the RER A at [severity], citing its 5 stations or not, cut [from] → [to] */
    private static tools.jackson.databind.JsonNode rerACut(String severity, String title, boolean citing, String... sections) {
        StringBuilder json = new StringBuilder("{\"disruptions\":[{\"id\":\"cut\",\"applicationPeriods\":[{\"begin\":\"20200101T000000\","
            + "\"end\":\"20991231T235959\"}],\"lastUpdate\":\"20261202T174538\",\"cause\":\"PERTURBATION\",\"severity\":\"" + severity + "\","
            + "\"title\":\"" + title + "\",\"message\":\"Interrompu\",\"impactedSections\":[");
        for (int k = 0; k < sections.length; k += 2) {
            json.append(k == 0 ? "" : ",").append("{\"lineId\":\"line:IDFM:C01742\",\"from\":{\"type\":\"stop_area\",\"id\":\"stop_area:")
                .append(sections[k]).append("\"},\"to\":{\"type\":\"stop_area\",\"id\":\"stop_area:").append(sections[k + 1]).append("\"}}");
        }
        json.append("]}],\"lines\":[{\"id\":\"line:IDFM:C01742\",\"impactedObjects\":[{\"type\":\"line\",\"id\":\"line:IDFM:C01742\","
            + "\"disruptionIds\":[\"cut\"]}");
        for (int n = 1; citing && n <= 5; n++) {
            json.append(",{\"type\":\"stop_point\",\"id\":\"stop_point:IDFM:monomodalStopPlace:4300").append(n)
                .append("\",\"disruptionIds\":[\"cut\"]}");
        }
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(json.append("]}]}").toString());
    }

    private final TrafficService.Snapshot snapshot = TrafficService.parse(Fixtures.json("prim/disruptions_bulk.json"), STOPS, NOW);

    @Test
    void leavesALinesUsualEndOfServiceOutOfItsDisruptions() {
        // T14 at 22:50, 5 December 2026: BLOQUANTE for its last train gone at 22:35
        String json = """
            {"disruptions":[
              {"id":"end","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"PERTURBATION",
               "severity":"BLOQUANTE","title":"Trafic interrompu sur toute la ligne jusqu'à 23h00 (fin de service)"},
              {"id":"early","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"TRAVAUX",
               "severity":"BLOQUANTE","title":"Fin de service anticipée à 21h30","message":"Travaux"},
              {"id":"works","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"TRAVAUX",
               "severity":"BLOQUANTE","title":"Bus 21 : Travaux - Arrêt(s) non desservi(s)","message":"De 21h jusqu'à la fin de service"}],
             "lines":[{"id":"line:IDFM:C02732","impactedObjects":[{"type":"line","id":"line:IDFM:C02732","disruptionIds":["end","early","works"]}]}]}""";

        List<Disruption> disruptions = TrafficService.parse(tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), STOPS, NOW)
            .forLine("C02732");

        // IDFM's level otherwise, whatever the title says
        assertThat(disruptions).extracting(Disruption::id, Disruption::severity).containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple("end", Severity.INFO),
            org.assertj.core.groups.Tuple.tuple("early", Severity.BLOCKING),
            org.assertj.core.groups.Tuple.tuple("works", Severity.BLOCKING));
        assertThat(TrafficService.isEndOfService("RER D : FIN DE SERVICE à 0h30")).isTrue();
        assertThat(TrafficService.isEndOfService("Fin de service avancée")).isFalse();
        assertThat(TrafficService.isEndOfService(null)).isFalse();
    }

    @Test
    void readsActiveDisruptionsOfALine() {
        Disruption stopped = snapshot.forLine("C01371").stream()
            .filter(disruption -> disruption.id().equals("metro-1-stopped")).findFirst().orElseThrow();

        assertThat(stopped.severity()).isEqualTo(Severity.BLOCKING);
        assertThat(stopped.category()).isEqualTo(Category.TRAFFIC);
        assertThat(stopped.cause()).isEqualTo("PERTURBATION");
        assertThat(stopped.active()).isTrue();
        assertThat(stopped.title()).isEqualTo("Métro 1 : trafic interrompu");
        assertThat(stopped.message()).isEqualTo("Trafic interrompu entre Châtelet et Nation.\n\nReprise estimée : 18h.");
        assertThat(stopped.lineIds()).containsExactly("C01371");
        // Paris time
        assertThat(stopped.updatedAt()).isEqualTo(Instant.parse("2026-10-10T06:00:00Z"));
    }

    @Test
    void namesTheImpactedSectionsLikeTheGtfs() {
        Disruption stopped = snapshot.forLine("C01371").stream()
            .filter(disruption -> disruption.id().equals("metro-1-stopped")).findFirst().orElseThrow();

        // Nation is not in the lookup: IDFM's name stays. Listed both ways: once.
        assertThat(stopped.sections()).containsExactly(new Section("C01371", "IDFM:70001", "Châtelet", "IDFM:70003", "Nation (Paris)"));
    }

    @Test
    void leavesOutPastDisruptionsAndTheFarFuture() {
        assertThat(snapshot.forLine("C01371")).extracting(Disruption::id).containsExactly("metro-1-stopped", "metro-1-stopped-again");
        assertThat(snapshot.forLine("C01742")).extracting(Disruption::id).containsExactly("rer-a-works");
    }

    @Test
    void keepsUpcomingWorksOfTheWeekWithTheirNextPeriod() {
        assertThat(snapshot.forLine("C01742")).singleElement().satisfies(works -> {
            assertThat(works.active()).isFalse();
            assertThat(works.category()).isEqualTo(Category.WORKS);
            assertThat(works.severity()).isEqualTo(Severity.DISRUPTED);
            // The earliest period still to come, although listed second
            assertThat(works.start()).isEqualTo(Instant.parse("2026-10-12T20:00:00Z"));
            assertThat(works.end()).isEqualTo(Instant.parse("2026-10-13T03:00:00Z"));
            assertThat(works.message()).isEqualTo("Pas de train entre Vincennes et Fontenay.\nBus de remplacement.");
        });
    }

    @Test
    void anImpactOnTheNetworkIsOneOnTheLine() {
        assertThat(snapshot.forLine("C02000")).extracting(Disruption::id).containsExactlyInAnyOrder("bus-38-delays", "bus-network-info");
        assertThat(snapshot.forLine("C02000")).extracting(Disruption::severity).containsExactlyInAnyOrder(Severity.DISRUPTED, Severity.INFO);
    }

    @Test
    void anImpactOnAStopPointBelongsToItsStopArea() {
        assertThat(snapshot.forStopArea("IDFM:70001")).singleElement().satisfies(closed -> {
            assertThat(closed.id()).isEqualTo("chatelet-bus-stop-closed");
            assertThat(closed.lineIds()).isEmpty();
        });
        assertThat(snapshot.forLine("C02000")).extracting(Disruption::id).doesNotContain("chatelet-bus-stop-closed");
    }

    @Test
    void aLineCutOnASectionOnlyClosesTheStationsInsideIt() {
        // As the RER A on 2 December 2026: cut between Vincennes and Val de Fontenay, next to each other, its 46 stations
        // cited as "very disrupted": none closed
        assertThat(TrafficService.parse(rerACut("IDFM:70002", "IDFM:70003"), RER_A_STOPS, NOW).closedStops()).isEmpty();
        // Cut from the 2nd to the 4th station (either way round): the 3rd
        assertThat(TrafficService.parse(rerACut("IDFM:70004", "IDFM:70002"), RER_A_STOPS, NOW).closedStops())
            .containsExactly(Map.entry("C01742", Set.of("IDFM:70003")));
        // ... to the 5th, the terminus: no train gets there either
        assertThat(TrafficService.parse(rerACut("IDFM:70005", "IDFM:70002"), RER_A_STOPS, NOW).closedStops())
            .containsExactly(Map.entry("C01742", Set.of("IDFM:70003", "IDFM:70004", "IDFM:70005")));
        // A section the branches can't place: every station cited, as without sections
        assertThat(TrafficService.parse(rerACut("IDFM:70002", "IDFM:79999"), RER_A_STOPS, NOW).closedStops().get("C01742")).hasSize(5);
        assertThat(TrafficService.parse(rerACut(), RER_A_STOPS, NOW).closedStops().get("C01742")).hasSize(5);
    }

    @Test
    void aDisruptionPublishedAgainWithoutItsSectionsOnlyClosesThoseOfItsTwin() {
        // The line L on 7 December 2026, cut between Saint-Lazare and Bécon: one copy with the section, citing nothing,
        // another one with the same words, no section, citing every station of the branches only disrupted
        String json = """
            {"disruptions":[
              {"id":"with-section","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"PERTURBATION",
               "severity":"BLOQUANTE","title":"RER A : S2 <-> S4 trafic interrompu","message":"Interrompu entre S2 et S4",
               "impactedSections":[{"lineId":"line:IDFM:C01742","from":{"type":"stop_area","id":"stop_area:IDFM:70002"},
                                    "to":{"type":"stop_area","id":"stop_area:IDFM:70004"}}]},
              {"id":"citing","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"PERTURBATION",
               "severity":"BLOQUANTE","title":"RER A : S2 <-> S4 trafic interrompu","message":"Interrompu entre S2 et S4"}],
             "lines":[{"id":"line:IDFM:C01742","impactedObjects":[
               {"type":"line","id":"line:IDFM:C01742","disruptionIds":["with-section"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43001","disruptionIds":["citing"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43003","disruptionIds":["citing"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43005","disruptionIds":["citing"]}]}]}""";

        assertThat(TrafficService.parse(tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), RER_A_STOPS, NOW).closedStops())
            .containsExactly(Map.entry("C01742", Set.of("IDFM:70003")));
    }

    @Test
    void placesASectionByItsStationsNamesWhenTheirStopAreasAreNotOnTheLine() {
        String json = """
            {"disruptions":[{"id":"cut","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"PERTURBATION",
               "severity":"BLOQUANTE","title":"RER A : trafic interrompu","message":"Interrompu",
               "impactedSections":[{"lineId":"line:IDFM:C01742","from":{"type":"stop_area","id":"stop_area:IDFM:479002","name":"S2"},
                                    "to":{"type":"stop_area","id":"stop_area:IDFM:479004","name":"s4"}}]}],
             "lines":[{"id":"line:IDFM:C01742","impactedObjects":[
               {"type":"line","id":"line:IDFM:C01742","disruptionIds":["cut"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43001","disruptionIds":["cut"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43003","disruptionIds":["cut"]},
               {"type":"stop_point","id":"stop_point:IDFM:monomodalStopPlace:43005","disruptionIds":["cut"]}]}]}""";

        assertThat(TrafficService.parse(tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), RER_A_STOPS, NOW).closedStops())
            .containsExactly(Map.entry("C01742", Set.of("IDFM:70003")));
    }

    @Test
    void closesASectionTheTitleSaysCutThoughIdfmOnlyRatesItDisrupted() {
        // "RER D : Stade de France <> Creil interrompu", PERTURBEE, its section given, no station cited
        assertThat(TrafficService.parse(rerACut("PERTURBEE", "RER A : W <> Y interrompu du 05 au 06/12.", false, "IDFM:70002", "IDFM:70005"),
            RER_A_STOPS, NOW).closedStops()).containsExactly(Map.entry("C01742", Set.of("IDFM:70003", "IDFM:70004", "IDFM:70005")));
        // Slowed down, not cut; or cut without saying where
        assertThat(TrafficService.parse(rerACut("PERTURBEE", "RER A : trafic perturbé entre W et Y", false, "IDFM:70002", "IDFM:70005"),
            RER_A_STOPS, NOW).closedStops()).isEmpty();
        assertThat(TrafficService.parse(rerACut("PERTURBEE", "RER A : trafic interrompu", true), RER_A_STOPS, NOW).closedStops()).isEmpty();
        assertThat(TrafficService.saysInterrupted("Interruption de trafic entre A et B")).isTrue();
    }

    @Test
    void leavesAnotherLinesStopsNotServedOffALineSharingThem() {
        // IDFM cites the 340's stops not served under the 140 too, at the stop they share (Gramme, 6 December 2026)
        String json = """
            {"disruptions":[{"id":"340","applicationPeriods":[{"begin":"20200101T000000","end":"20991231T235959"}],"cause":"TRAVAUX",
               "severity":"BLOQUANTE","title":"Bus 340 : Travaux - Arrêt(s) non desservi(s)"}],
             "lines":[
               {"id":"line:IDFM:C01166","impactedObjects":[{"type":"stop_point","id":"stop_point:IDFM:1003","disruptionIds":["340"]}]},
               {"id":"line:IDFM:C01340","impactedObjects":[{"type":"stop_point","id":"stop_point:IDFM:1003","disruptionIds":["340"]}]}]}""";
        TrafficService.StopLookup lookup = new TrafficService.StopLookup() {
            @Override
            public Map<String, String> stopAreasOfQuays(Collection<String> quayIds) {
                return STOPS.stopAreasOfQuays(quayIds);
            }

            @Override
            public Map<String, String> names(Collection<String> stopAreaIds) {
                return STOPS.names(stopAreaIds);
            }

            @Override
            public Optional<Set<String>> between(String lineId, String fromId, String toId) {
                return Optional.empty();
            }

            @Override
            public Optional<String> lineName(String lineId) {
                return Optional.of(Map.of("C01166", "140", "C01340", "340").get(lineId));
            }
        };

        TrafficService.Snapshot parsed = TrafficService.parse(tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), lookup, NOW);

        assertThat(parsed.forLineStops("C01166")).isEmpty();
        assertThat(parsed.forLineStops("C01340")).extracting(Disruption::id).containsExactly("340");
        assertThat(parsed.closedStops()).containsExactly(Map.entry("C01340", Set.of("IDFM:70001")));
        // The stop's own page has it
        assertThat(parsed.forStopArea("IDFM:70001")).extracting(Disruption::id).containsExactly("340");
        // Without the line's names, every line citing it
        assertThat(TrafficService.parse(tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), STOPS, NOW).closedStops())
            .containsOnlyKeys("C01166", "C01340");

        assertThat(TrafficService.namesLine("Bus 340 : Travaux", "340")).isTrue();
        assertThat(TrafficService.namesLine("Bus 340 : Travaux", "40")).isFalse();
        assertThat(TrafficService.namesLine("RER D : Stade de France <> Creil interrompu", "D")).isTrue();
        assertThat(TrafficService.namesLine("Travaux à la gare", "A")).isFalse();
        assertThat(TrafficService.namesLine("Ligne N12 - arrêt Cité non desservi", "N12")).isTrue();
    }

    @Test
    void stopsBetweenTwoStationsOfABranch() {
        assertThat(TrafficService.stopsBetween(RER_A, "IDFM:70002", "IDFM:70004")).contains(Set.of("IDFM:70003"));
        // The terminus at an end of the section with it
        assertThat(TrafficService.stopsBetween(RER_A, "IDFM:70001", "IDFM:70004")).contains(Set.of("IDFM:70001", "IDFM:70002", "IDFM:70003"));
        assertThat(TrafficService.stopsBetween(RER_A, "IDFM:70003", "IDFM:70003")).contains(Set.of("IDFM:70003"));
        assertThat(TrafficService.stopsBetween(RER_A, "IDFM:70003", "IDFM:79999")).isEmpty();
    }

    @Test
    void aStopOfALineNotServedIsOneOfItsDisruptionsAndClosesTheStopForIt() {
        // "Bus 38 : arrêt Châtelet non desservi" impacts a stop point listed under the bus 38, blocking and active
        assertThat(snapshot.forLineStops("C02000")).extracting(Disruption::id).containsExactly("chatelet-bus-stop-closed");
        assertThat(snapshot.closedStops()).containsExactly(Map.entry("C02000", Set.of("IDFM:70001")));
    }

    @Test
    void aLinesTrafficCountsItsStopsNotServedButNotTheirWorks() {
        // "Bus 38 : arrêt Châtelet non desservi" only impacts a stop point: the line is rated as its page shows it,
        // the worst first
        LineTraffic bus = TrafficService.trafficOf(new LineSummary("C02000", "38", "38", TransportMode.BUS, "82C8E6", "000000"), snapshot);
        assertThat(bus.severity()).isEqualTo(Severity.BLOCKING);
        assertThat(bus.titles()).containsExactly(
            "Bus 38 : arrêt Châtelet non desservi", "Bus 38 : manifestation, retards", "Bus : nouveaux horaires");
        assertThat(bus.works()).isFalse();
        // A station of the RER A in works: its works sign, no severity
        LineTraffic rer = TrafficService.trafficOf(RER_A.line(), snapshot);
        assertThat(rer.severity()).isNull();
        assertThat(rer.works()).isTrue();
    }

    @Test
    void worksAreMarkedWhenNothingWorseGoesOn() {
        // A station of the line in works, the line itself fine: works
        assertThat(TrafficService.hasWorksOnly(snapshot.forLine("C01742").stream().filter(Disruption::active).toList(),
            snapshot.forLineStops("C01742"))).isTrue();
        // Upcoming works only: not now
        assertThat(TrafficService.hasWorksOnly(List.of(), snapshot.forLine("C01742"))).isFalse();
        // The metro 1 interrupted: its trouble is no works
        Disruption works = snapshot.forLineStops("C01742").getFirst();
        assertThat(TrafficService.hasWorksOnly(snapshot.forLine("C01371"), List.of(works))).isFalse();
        // An information on the line doesn't hide the works
        Disruption info = snapshot.forLine("C02000").stream().filter(d -> d.severity() == Severity.INFO).findFirst().orElseThrow();
        assertThat(TrafficService.hasWorksOnly(List.of(info), List.of(works))).isTrue();
    }

    @Test
    void theLinePageListsTheDisruptionsOfItsStops() {
        DisruptionsClient disruptionsClient = mock(DisruptionsClient.class);
        when(disruptionsClient.getDisruptions()).thenReturn(Fixtures.json("prim/disruptions_bulk.json"));
        NetworkRepository networkRepository = mock(NetworkRepository.class);
        when(networkRepository.findStopAreasOfQuays(any())).thenReturn(Map.of("IDFM:1003", "IDFM:70001"));
        TrafficService service = new TrafficService(disruptionsClient, mock(ElevatorClient.class), mock(NetworkService.class), networkRepository,
            new TaskJournal(java.time.Clock.systemUTC()));

        assertThat(service.getLineDisruptions("C02000")).extracting(Disruption::id)
            .containsExactly("chatelet-bus-stop-closed", "bus-38-delays", "bus-network-info");
        assertThat(service.getClosedStops("C02000")).containsExactly("IDFM:70001");
        assertThat(service.getClosedStops("C01371")).isEmpty();
    }

    @Test
    void withoutTrafficNoStopIsClosed() {
        DisruptionsClient disruptionsClient = mock(DisruptionsClient.class);
        when(disruptionsClient.getDisruptions()).thenThrow(new IllegalStateException("PRIM is down"));
        TrafficService service = new TrafficService(disruptionsClient, mock(ElevatorClient.class), mock(NetworkService.class),
            mock(NetworkRepository.class), new TaskJournal(java.time.Clock.systemUTC()));

        assertThat(service.getClosedStops("C02000")).isEmpty();
    }

    @Test
    void theTrafficIsGoodUntilPrimPublishesItAgain() {
        // Published at 17:58:16 every minute, given a few seconds later
        Instant published = Instant.parse("2026-12-12T17:58:16Z");

        assertThat(TrafficService.goodFor(published, published.plusSeconds(8))).isEqualTo(Duration.ofSeconds(60));
        assertThat(TrafficService.goodFor(published, published.plusSeconds(40))).isEqualTo(Duration.ofSeconds(28));
        // PRIM late to publish: not asked at each request
        assertThat(TrafficService.goodFor(published, published.plusSeconds(300))).isEqualTo(Duration.ofSeconds(20));
        assertThat(TrafficService.goodFor(null, published)).isEqualTo(Duration.ofSeconds(60));
        assertThat(snapshot.publishedAt()).isEqualTo(Instant.parse("2026-10-10T06:00:00Z"));
    }

    @Test
    void countsTheKeptDisruptions() {
        assertThat(snapshot.disruptionCount()).isEqualTo(7);
    }

    @Test
    void readsTheElevatorsOutOfOrder() {
        Map<String, List<Disruption>> elevators = TrafficService.parseElevators(Fixtures.json("opendata/etat-des-ascenseurs.json"));

        // Available and unknown ones left out
        assertThat(elevators).containsOnlyKeys("IDFM:70001", "IDFM:70003");
        assertThat(elevators.get("IDFM:70001")).singleElement().satisfies(elevator -> {
            assertThat(elevator.id()).isEqualTo("RATP:LiftEquipment:1:LOC");
            assertThat(elevator.category()).isEqualTo(Category.ELEVATOR);
            assertThat(elevator.severity()).isEqualTo(Severity.INFO);
            assertThat(elevator.active()).isTrue();
            assertThat(elevator.title()).isEqualTo("Ascenseur hors service : Ligne M1 direction Nation");
            assertThat(elevator.message()).isEqualTo("Niveau 0 : sortie 2, rue de Rivoli");
            assertThat(elevator.cause()).isEqualTo("liftFailure");
            assertThat(elevator.start()).isEqualTo(Instant.parse("2026-10-09T04:11:00Z"));
            assertThat(elevator.lineIds()).isEmpty();
        });
        assertThat(elevators.get("IDFM:70003")).singleElement()
            .satisfies(elevator -> assertThat(elevator.title()).isEqualTo("Ascenseur hors service"));
    }

    @Test
    void aStopTellsItsLinesDisruptionsTheBusesInformationAside() {
        DisruptionsClient disruptionsClient = mock(DisruptionsClient.class);
        when(disruptionsClient.getDisruptions()).thenReturn(Fixtures.json("prim/disruptions_bulk.json"));
        ElevatorClient elevatorClient = mock(ElevatorClient.class);
        when(elevatorClient.getElevators()).thenReturn(tools.jackson.databind.json.JsonMapper.builder().build().readTree("[]"));
        NetworkRepository networkRepository = mock(NetworkRepository.class);
        when(networkRepository.findStopAreasOfQuays(any())).thenReturn(Map.of("IDFM:1003", "IDFM:70001"));
        TrafficService service = new TrafficService(disruptionsClient, elevatorClient, mock(NetworkService.class), networkRepository,
            new TaskJournal(java.time.Clock.systemUTC()));
        StopAreaDetail chatelet = new StopAreaDetail("IDFM:70001", "Châtelet", 48.8584, 2.3470, (short) 0, List.of(
            new LineSummary("C01371", "1", "Métro 1", TransportMode.METRO, "FFCD00", "000000"),
            new LineSummary("C02000", "38", "38", TransportMode.BUS, "0055C8", "FFFFFF")), List.of(), List.of(), List.of());

        // The bus 38's delays as the metro's stop (the red or orange mark of its badge on the map), not the buses' new
        // timetables (information)
        assertThat(service.getStopDisruptions(chatelet)).extracting(Disruption::id)
            .contains("chatelet-bus-stop-closed", "metro-1-stopped", "bus-38-delays")
            .doesNotContain("bus-network-info", "metro-1-past");
    }

    @Test
    void aStopTellsWhichOfItsDisruptionsTouchIt() {
        DisruptionsClient disruptionsClient = mock(DisruptionsClient.class);
        when(disruptionsClient.getDisruptions()).thenReturn(Fixtures.json("prim/disruptions_bulk.json"));
        ElevatorClient elevatorClient = mock(ElevatorClient.class);
        when(elevatorClient.getElevators()).thenReturn(Fixtures.json("opendata/etat-des-ascenseurs.json"));
        NetworkRepository networkRepository = mock(NetworkRepository.class);
        when(networkRepository.findStopAreasOfQuays(any())).thenReturn(Map.of("IDFM:1003", "IDFM:70001"));
        TrafficService service = new TrafficService(disruptionsClient, elevatorClient, mock(NetworkService.class), networkRepository,
            new TaskJournal(java.time.Clock.systemUTC()));
        StopAreaDetail chatelet = new StopAreaDetail("IDFM:70001", "Châtelet", 48.8584, 2.3470, (short) 0, List.of(
            new LineSummary("C01371", "1", "Métro 1", TransportMode.METRO, "FFCD00", "000000"),
            new LineSummary("C02000", "38", "38", TransportMode.BUS, "0055C8", "FFFFFF")), List.of(), List.of(), List.of());

        // Its elevator, its bus stop closed, the metro cut from there, the bus 38's whole line: all of them here
        assertThat(service.getStopDisruptions(chatelet)).isNotEmpty().allSatisfy(disruption -> assertThat(disruption.here()).isTrue());
        // Elsewhere, nothing is said
        assertThat(service.getLineDisruptions("C01371")).allSatisfy(disruption -> assertThat(disruption.here()).isNull());
    }

    @Test
    void aSectionOfTheLineTouchesTheStopsItHoldsOrEndsAt() {
        Disruption cut = TrafficService.parse(rerACut("IDFM:70002", "IDFM:70004"), RER_A_STOPS, NOW).forLine("C01742").getFirst();
        Disruption wholeLine = TrafficService.parse(rerACut(), RER_A_STOPS, NOW).forLine("C01742").getFirst();

        // Its ends and the station between them
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70002", Set.of(), RER_A_STOPS)).isTrue();
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70003", Set.of(), RER_A_STOPS)).isTrue();
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70004", Set.of(), RER_A_STOPS)).isTrue();
        // Works at the other end of the line
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70001", Set.of(), RER_A_STOPS)).isFalse();
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70005", Set.of(), RER_A_STOPS)).isFalse();
        // Without a section, the whole line, unless it cites other stops (works in a station); a section the branches don't
        // place, as nothing says it is elsewhere
        assertThat(TrafficService.touches(wholeLine, "C01742", "IDFM:70001", Set.of(), RER_A_STOPS)).isTrue();
        assertThat(TrafficService.touches(wholeLine, "C01742", "IDFM:70001", Set.of("IDFM:70004"), RER_A_STOPS)).isFalse();
        assertThat(TrafficService.touches(cut, "C01742", "IDFM:70001", Set.of(), STOPS)).isTrue();
    }

    @Test
    void withoutElevatorDataTheStopsKeepTheirTrafficAndTryAgainLater() {
        DisruptionsClient disruptionsClient = mock(DisruptionsClient.class);
        when(disruptionsClient.getDisruptions()).thenReturn(Fixtures.json("prim/disruptions_bulk.json"));
        ElevatorClient elevatorClient = mock(ElevatorClient.class);
        when(elevatorClient.getElevators()).thenThrow(new IllegalStateException("Opendatasoft is down"));
        NetworkRepository networkRepository = mock(NetworkRepository.class);
        when(networkRepository.findStopAreasOfQuays(any())).thenReturn(Map.of("IDFM:1003", "IDFM:70001"));
        TrafficService service = new TrafficService(disruptionsClient, elevatorClient, mock(NetworkService.class), networkRepository,
            new TaskJournal(java.time.Clock.systemUTC()));
        StopAreaDetail chatelet = new StopAreaDetail("IDFM:70001", "Châtelet", 48.8584, 2.3470, (short) 0, List.of(), List.of(), List.of(), List.of());

        assertThat(service.getStopDisruptions(chatelet)).extracting(Disruption::id).containsExactly("chatelet-bus-stop-closed");
        assertThat(service.getStopDisruptions(chatelet)).hasSize(1);

        // Not asked again at each request: in 5 min
        verify(elevatorClient, times(1)).getElevators();
        verify(disruptionsClient, times(1)).getDisruptions();
        assertThat(service.elevatorsSnapshotTime()).isPresent();
    }

    @Test
    void turnsHtmlMessagesIntoPlainText() {
        assertThat(TrafficService.toPlainText("<p>Ligne&nbsp;1&#160;: <b>interrompue</b></p><ul><li>Bus &amp; tram</li><li>RER&#x20;A</li></ul>"))
            .isEqualTo("Ligne 1 : interrompue\n\n• Bus & tram\n• RER A");
        assertThat(TrafficService.toPlainText("L&rsquo;arrêt &laquo;Nation&raquo; &unknown;"))
            .isEqualTo("L’arrêt «Nation» &unknown;");
        assertThat(TrafficService.toPlainText("  ")).isNull();
        assertThat(TrafficService.toPlainText(null)).isNull();
    }
}
