package com.gdamiens.website.service;

import com.gdamiens.website.client.PrimAnswer;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.client.StopCall;
import com.gdamiens.website.controller.object.v2.Departure;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DepartureServiceTest {

    @ParameterizedTest
    @CsvSource({
        "Gare de Lyon, Gare de Lyon, true",
        "Paris Gare de Lyon, Gare de Lyon, true",
        "GARE DE LYON (Paris), Gare de Lyon, true",
        "Châtelet, Chatelet, true",
        "Gare de Lyonnais, Gare de Lyon, false",
        "Nation, Gare de Lyon, false",
    })
    void recognizesVehiclesEndingHere(String destination, String stop, boolean terminating) {
        assertThat(DepartureService.isTerminating(destination, new StopAreaSummary("IDFM:1", stop, 0, 0, null, List.of())))
            .isEqualTo(terminating);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POPI", "TETE31", "ZEUS"})
    void recognizesMissionCodes(String value) {
        assertThat(DepartureService.isMission(value)).isTrue();
        assertThat(DepartureService.isTrainNumber(value)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"154023", "8601"})
    void recognizesTrainNumbers(String value) {
        assertThat(DepartureService.isTrainNumber(value)).isTrue();
        assertThat(DepartureService.isMission(value)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"popi", "POPIPOPI", "12", "", "Gare de Lyon"})
    void ignoresOtherNames(String value) {
        assertThat(DepartureService.isMission(value)).isFalse();
        assertThat(DepartureService.isTrainNumber(value)).isFalse();
    }

    @Test
    void aReplacementBusHasNoPlatform() {
        // Its real time names the station it stands for (Place de Belgique / Bécon les Bruyères, 26 November 2026)
        StopCall call = new StopCall("C01847", "Paris Saint-Lazare", null, Instant.parse("2026-11-26T00:15:00Z"), null, null,
            "onTime", null, "BECON LES BRUYERES", false, null, null, "Place de Belgique / Bécon les Bruyères", "IDFM:8082", null, null, null, null, null);
        LineSummary bus = new LineSummary("C01847", "L", "Remplacement Transilien L", TransportMode.BUS, "D282BE", "FFFFFF", true);
        LineSummary train = new LineSummary("C01740", "L", "L", TransportMode.TRANSILIEN, "D282BE", "FFFFFF");

        assertThat(DepartureService.toDeparture(call, bus).platform()).isNull();
        assertThat(DepartureService.toDeparture(call, train).platform()).isEqualTo("BECON LES BRUYERES");
    }

    @Test
    void nobodyBoardsATrainEndingItsTripHere() {
        StopAreaSummary plaisir = new StopAreaSummary("IDFM:47885", "Plaisir - Grignon", 0, 0, null, List.of());
        // The real time says so (IDFM's new platform), whatever the destination's name
        assertThat(DepartureService.boards(passage("Plaisir Grignon (gare)", false), plaisir)).isFalse();
        assertThat(DepartureService.boards(passage("Paris Montparnasse", true), plaisir)).isTrue();
        // Else by the destination's name
        assertThat(DepartureService.boards(passage("Plaisir - Grignon", null), plaisir)).isFalse();
        assertThat(DepartureService.boards(passage("Plaisir - Grignon", true), plaisir)).isFalse();
        assertThat(DepartureService.boards(passage("Paris Montparnasse", null), plaisir)).isTrue();
    }

    @Test
    void aVehicleStandingAtTheStopStaysListedPastItsTime() {
        Instant now = SEVEN_PM;
        // Left over a minute ago
        assertThat(DepartureService.current(departure(now.minusSeconds(90), "onTime", null), now)).isFalse();
        // Still there by the real time (arrived): kept up to 10 min after its time
        assertThat(DepartureService.current(departure(now.minusSeconds(300), "arrived", true), now)).isTrue();
        assertThat(DepartureService.current(departure(now.minusSeconds(660), "arrived", true), now)).isFalse();
        // Not for VehicleAtStop alone, said a minute and more after it left
        assertThat(DepartureService.current(departure(now.minusSeconds(300), "onTime", true), now)).isFalse();
        assertThat(DepartureService.current(departure(now.plusSeconds(60), "departed", false), now)).isTrue();
    }

    @Test
    void arrivedMeansAtTheStopAndDepartedNoMore() {
        StopCall arrived = withStatus("arrived", false);
        StopCall departed = withStatus("departed", true);
        StopCall said = withStatus("delayed", true);

        assertThat(DepartureService.toDeparture(arrived, null).atStop()).isTrue();
        assertThat(DepartureService.toDeparture(departed, null).atStop()).isFalse();
        assertThat(DepartureService.toDeparture(said, null).atStop()).isTrue();
        assertThat(DepartureService.toDeparture(said, null).status()).isEqualTo("delayed");
    }

    @Test
    void aDepartureCarriesTheTrainLengthAndTheNote() {
        StopCall call = new StopCall("C01740", "Paris Saint-Lazare", null, SEVEN_PM, null, null, "onTime", null, "2", false, null, null,
            "Saint-Cloud", "IDFM:1", true, "short", "Arrêt reporté", null, null);

        Departure departure = DepartureService.toDeparture(call, null);

        assertThat(departure.trainLength()).isEqualTo("short");
        assertThat(departure.note()).isEqualTo("Arrêt reporté");
    }

    @Test
    void aVehicleNobodyMayGetOffIsNoArrival() {
        PrimRealtimeClient prim = mock(PrimRealtimeClient.class);
        DepartureService service = new DepartureService(mock(NetworkService.class), mock(NetworkRepository.class), prim,
            mock(TrafficService.class));
        when(prim.getStopCalls("IDFM:72124")).thenReturn(new PrimAnswer<>(List.of(
            arriving("134706", "C", null),
            arriving("134708", "C", false),
            arriving("134710", "A", true)), null));

        assertThat(service.getArrivals("IDFM:72124", "C01740"))
            .extracting(DepartureService.Arrival::trainNumber, DepartureService.Arrival::platform)
            .containsExactly(tuple("134706", "C"), tuple("134710", "A"));
    }

    @Test
    void aTrainPrimStopsGivingAboutItsTimeStaysAMinuteAfterIt() {
        StopCall train = train("133546", "POVA", 0);
        StopCall next = train("133548", "POVA", 15);

        // Gone from the answer 20 s before its time, then 50 s after it: still listed, no longer said at the stop
        List<StopCall> kept = DepartureService.withVanished(List.of(train, next), List.of(next), SEVEN_PM.minusSeconds(20));
        assertThat(kept).extracting(StopCall::vehicleJourneyName).containsExactlyInAnyOrder("133546", "133548");
        assertThat(DepartureService.withVanished(kept, List.of(next), SEVEN_PM.plusSeconds(50))).hasSize(2)
            .filteredOn(call -> call.vehicleJourneyName().equals("133546")).singleElement()
            .satisfies(call -> assertThat(call.vehicleAtStop()).isNull());
        // A minute after it, gone; missing long before its time, as PRIM says
        assertThat(DepartureService.withVanished(kept, List.of(next), SEVEN_PM.plusSeconds(61))).containsExactly(next);
        assertThat(DepartureService.withVanished(List.of(train, next), List.of(next), SEVEN_PM.minusSeconds(120))).containsExactly(next);
    }

    @Test
    void aTrainStillGivenOrSaidGoneIsNotKeptTwice() {
        StopCall train = train("133546", "POVA", 0);
        // The same one, late; then without its number, by its mission
        StopCall late = train("133546", "POVA", 4);
        StopCall unnumbered = train(null, "POVA", 1);
        assertThat(DepartureService.withVanished(List.of(train), List.of(late), SEVEN_PM)).containsExactly(late);
        assertThat(DepartureService.withVanished(List.of(train), List.of(unnumbered), SEVEN_PM)).containsExactly(unnumbered);
        // Left, cancelled, or a vehicle without name that the next one can't be told from
        assertThat(DepartureService.withVanished(List.of(withStatus("departed", false), withStatus("cancelled", false),
            call("C01371", "La Défense", "Nation", 0, 0, null)), List.of(), SEVEN_PM)).isEmpty();
        StopCall departed = new StopCall("C01740", "Paris Saint-Lazare", null, SEVEN_PM, null, null, "departed", null, null, false, "133546",
            null, "S", null, null, null, null, null, null);
        assertThat(DepartureService.withVanished(List.of(departed), List.of(), SEVEN_PM)).isEmpty();
    }

    private static StopCall train(String number, String mission, int minutes) {
        Instant time = SEVEN_PM.plusSeconds(minutes * 60L);
        return new StopCall("C01740", "Paris Saint-Lazare", null, time, null, null, "onTime", null, "2", true, number, mission,
            "La Défense", null, null, null, null, null, null);
    }

    private static StopCall arriving(String train, String platform, Boolean alighting) {
        return new StopCall("C01740", "Paris Saint-Lazare", null, SEVEN_PM, null, SEVEN_PM, null, null, platform, false, train, null,
            "Bécon les Bruyères", null, null, null, null, platform, alighting);
    }

    private static StopCall withStatus(String status, boolean atStop) {
        return new StopCall("C01740", "Paris Saint-Lazare", null, SEVEN_PM, null, null, status, null, null, atStop, null, null, "S", null,
            null, null, null, null, null);
    }

    private static StopCall passage(String destination, Boolean boarding) {
        return new StopCall("C01736", destination, null, SEVEN_PM, null, null, null, null, null, false, null, null, "Plaisir - Grignon",
            null, boarding, null, null, null, null);
    }

    private static Departure departure(Instant time, String status, Boolean atStop) {
        return new Departure(time, time, true, status, null, atStop, null, null, null, null, null);
    }

    private static final Instant SEVEN_PM = Instant.parse("2026-10-12T19:00:00Z");

    private static StopCall call(String line, String destination, String stop, int minutes, int seconds, String train) {
        Instant time = SEVEN_PM.plusSeconds(minutes * 60L + seconds);
        return new StopCall(line, destination, null, time, null, null, "onTime", null, null, false, null, train, stop, null, null, null, null, null, null);
    }

    @Test
    void leavesOutTheBusesSeenAgainAtANeighbourStop() {
        // Bus 22 at Gare Saint-Lazare, then at Pasquier - Anjou, both in the stop area (measured 12 October 2026)
        List<StopCall> calls = List.of(
            call("C01074", "Porte de Saint-Cloud", "Pasquier - Anjou", 28, 34, null),
            call("C01074", "Porte de Saint-Cloud", "Pasquier - Anjou", 39, 30, null),
            call("C01074", "Porte de Saint-Cloud", "Gare Saint-Lazare", 28, 0, null),
            call("C01074", "Porte de Saint-Cloud", "Gare Saint-Lazare", 39, 0, null),
            // Another line at the neighbour stop stays
            call("C01024", "Gare Saint-Lazare", "Pasquier - Anjou", 30, 0, null));

        assertThat(DepartureService.withoutNeighbourStopRepeats(calls))
            .extracting(StopCall::stopName, StopCall::lineId)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("Gare Saint-Lazare", "C01074"),
                org.assertj.core.groups.Tuple.tuple("Gare Saint-Lazare", "C01074"),
                org.assertj.core.groups.Tuple.tuple("Pasquier - Anjou", "C01024"));
    }

    @Test
    void stillTellsTheStopFurtherAlongForFrequentBuses() {
        // Every 4 min: a Pasquier passage is also 3.5 min before the next Saint-Lazare one
        List<StopCall> calls = List.of(
            call("C01074", "Porte de Saint-Cloud", "Gare Saint-Lazare", 28, 0, null),
            call("C01074", "Porte de Saint-Cloud", "Pasquier - Anjou", 28, 30, null),
            call("C01074", "Porte de Saint-Cloud", "Gare Saint-Lazare", 32, 0, null),
            call("C01074", "Porte de Saint-Cloud", "Pasquier - Anjou", 32, 30, null));

        assertThat(DepartureService.withoutNeighbourStopRepeats(calls)).extracting(StopCall::stopName).containsOnly("Gare Saint-Lazare");
    }

    @Test
    void keepsTheTrainsOfAStationsPlatformsAndOtherTrains() {
        // Platforms of a station share its name: never compared
        List<StopCall> platforms = List.of(
            call("C01742", "Marne-la-Vallée", "Châtelet-Les Halles", 2, 0, null),
            call("C01742", "Marne-la-Vallée", "Châtelet-Les Halles", 4, 0, null));
        assertThat(DepartureService.withoutNeighbourStopRepeats(platforms)).hasSize(2);

        // Different train numbers are different trains, even at stops of different names
        List<StopCall> trains = List.of(
            call("C01727", "Versailles", "Gare d'Austerlitz", 2, 0, "PAUL12"),
            call("C01727", "Versailles", "Austerlitz souterrain", 3, 0, "PAUL14"));
        assertThat(DepartureService.withoutNeighbourStopRepeats(trains)).hasSize(2);
    }
}
