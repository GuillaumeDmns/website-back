package com.gdamiens.website.client;

import com.gdamiens.website.client.siri.IDFMResponse;
import com.gdamiens.website.client.siri.MonitoredStopVisit;
import com.gdamiens.website.support.Fixtures;
import com.gdamiens.website.support.SiriJson;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StopCallTest {

    @Test
    void readsAStopMonitoringVisit() {
        Instant aimed = Instant.parse("2026-10-10T08:00:00Z");
        Instant expected = Instant.parse("2026-10-10T08:02:00Z");
        StopCall call = StopCall.from(visits(new SiriJson.Visit("C01742", "Marne-la-Vallée", aimed, expected, "2", "UPAC", "154023",
            "Châtelet-Les Halles")).getFirst());

        assertThat(call.lineId()).isEqualTo("C01742");
        assertThat(call.destination()).isEqualTo("Marne-la-Vallée");
        assertThat(call.aimedTime()).isEqualTo(aimed);
        assertThat(call.departureTime()).isEqualTo(expected);
        assertThat(call.arrivalTime()).isEqualTo(expected);
        assertThat(call.platform()).isEqualTo("2");
        assertThat(call.journeyNote()).isEqualTo("UPAC");
        assertThat(call.vehicleJourneyName()).isEqualTo("154023");
        assertThat(call.stopName()).isEqualTo("Châtelet-Les Halles");
    }

    @Test
    void readsTheNewRealTimePlatformFormat() {
        Instant aimed = Instant.parse("2026-10-10T08:00:00Z");
        Instant expected = Instant.parse("2026-10-10T08:02:00Z");
        String answer = SiriJson.newPlatform(SiriJson.stopMonitoring(List.of(new SiriJson.Visit("C01742", "Marne-la-Vallée", aimed, expected,
            "2", "UPAC", "154023", "Châtelet-Les Halles"))));
        assertThat(answer).contains("\"DestinationName\":{\"value\":\"Marne-la-Vallée\"}", "RecordedCalls", "IVTR_NG_HET:ResponseMessage::",
            "\"JourneyPatternName\":{\"value\":\"UPAC\"}").doesNotContain("JourneyNote");

        IDFMResponse response = PrimRealtimeClient.SIRI_JSON.readValue(answer, IDFMResponse.class);
        StopCall call = StopCall.from(response.getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit()
            .getFirst());

        assertThat(call.lineId()).isEqualTo("C01742");
        assertThat(call.destination()).isEqualTo("Marne-la-Vallée");
        assertThat(call.departureTime()).isEqualTo(expected);
        assertThat(call.platform()).isEqualTo("2");
        assertThat(call.journeyNote()).isEqualTo("UPAC");
        assertThat(call.vehicleJourneyName()).isEqualTo("154023");
        assertThat(call.stopName()).isEqualTo("Châtelet-Les Halles");
    }

    @Test
    void readsTheMissionCodeOfTheJourneyPatternNameGivenAsText() {
        String answer = SiriJson.newPlatform(SiriJson.stopMonitoring(List.of(new SiriJson.Visit("C01742", "Marne-la-Vallée",
            Instant.parse("2026-10-10T08:00:00Z"), null, "2", "UPAC", "154023", "Châtelet-Les Halles"))))
            .replace("\"JourneyPatternName\":{\"value\":\"UPAC\"}", "\"JourneyPatternName\":\"UPAC\"");
        assertThat(answer).contains("\"JourneyPatternName\":\"UPAC\"");

        IDFMResponse response = PrimRealtimeClient.SIRI_JSON.readValue(answer, IDFMResponse.class);
        StopCall call = StopCall.from(response.getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit()
            .getFirst());

        assertThat(call.journeyNote()).isEqualTo("UPAC");
    }

    @Test
    void fallsBackToTheAimedTimeAndIgnoresUnknownPlatforms() {
        Instant aimed = Instant.parse("2026-10-10T08:00:00Z");
        StopCall call = StopCall.from(visits(new SiriJson.Visit("C01371", "La Défense", aimed, null, "unknown", null, null)).getFirst());

        assertThat(call.departureTime()).isEqualTo(aimed);
        assertThat(call.platform()).isNull();
    }

    @Test
    void skipsVisitsWithoutLine() {
        assertThat(StopCall.from(new MonitoredStopVisit())).isNull();
        assertThat(StopCall.from(null)).isNull();
    }

    @Test
    void readsTheQuayOfTheVisit() {
        StopCall call = StopCall.from(visits(new SiriJson.Visit("C00342", "Gare de la Croix de Berny", null, Instant.parse("2026-11-26T08:00:00Z"),
            null, null, null, "Marcel Maillard", "IDFM:12274")).getFirst());
        assertThat(call.quayId()).isEqualTo("IDFM:12274");
        // Without one, or a stop area instead
        assertThat(StopCall.from(visits(new SiriJson.Visit("C00342", "Gare de la Croix de Berny", null, Instant.parse("2026-11-26T08:00:00Z"),
            null, null, null)).getFirst()).quayId()).isNull();
        assertThat(SiriValues.quayId("STIF:StopArea:SP:69767:")).isNull();
        assertThat(SiriValues.quayId("STIF:StopPoint:Q::")).isNull();
        assertThat(SiriValues.quayId("")).isNull();
        assertThat(SiriValues.quayId(null)).isNull();
    }

    @Test
    void readsIdfmsSampleOfItsNewPlatform() {
        // IDFM's sample answer for the new platform (Plaisir - Grignon, sent on 30 November 2026): asked for the stop area,
        // each visit gives it as MonitoringRef, its quay in the stop assignments
        List<StopCall> calls = PrimRealtimeClient.SIRI_JSON.readValue(Fixtures.json("prim/stop-monitoring-new-platform.json").toString(),
                IDFMResponse.class)
            .getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit().stream()
            .map(StopCall::from).toList();

        StopCall leaving = calls.get(0);
        assertThat(leaving.destination()).isEqualTo("Paris Montparnasse");
        assertThat(leaving.quayId()).isEqualTo("IDFM:472978");
        assertThat(leaving.platform()).isEqualTo("2");
        assertThat(leaving.departureStatus()).isEqualTo("delayed");
        assertThat(leaving.boarding()).isTrue();
        assertThat(leaving.trainLength()).isEqualTo("long");
        assertThat(leaving.departureTime()).isEqualTo(Instant.parse("2026-10-23T08:00:20Z"));

        // Ending its trip there: no departure time (""), no quay of departure (""), nobody boards
        StopCall ending = calls.get(1);
        assertThat(ending.boarding()).isFalse();
        assertThat(ending.quayId()).isEqualTo("IDFM:470807");
        assertThat(ending.expectedDeparture()).isNull();
        assertThat(ending.departureTime()).isEqualTo(Instant.parse("2026-10-23T08:05:30Z"));

        assertThat(calls.get(2).departureStatus()).isEqualTo("onTime");
    }

    @Test
    void readsTheArrivalPlatformAndWhetherOneMayGetOff() {
        String answer = SiriJson.stopMonitoring(List.of(new SiriJson.Visit("C01740", "Paris Saint-Lazare", Instant.parse("2026-12-01T22:00:00Z"),
                null, "C", null, null, "Bécon les Bruyères")))
            .replace("\"ArrivalPlatformName\"", "\"ArrivalBoardingActivity\":\"noAlighting\",\"DeparturePlatformName\":{\"value\":\"D\"},"
                + "\"ArrivalPlatformName\"");
        StopCall call = StopCall.from(PrimRealtimeClient.SIRI_JSON.readValue(answer, IDFMResponse.class)
            .getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit().getFirst());

        assertThat(call.platform()).isEqualTo("D");
        assertThat(call.arrivalPlatform()).isEqualTo("C");
        assertThat(call.alighting()).isFalse();
        assertThat(StopCall.alighting("alighting")).isTrue();
        assertThat(StopCall.alighting("")).isNull();
    }

    @Test
    void leavesOutTheSignFragmentsMadeToComeBeforeATime() {
        // "167 Piscine - Patinoire · BUS ESTIME DANS · 37 min" in the departures around Bécon
        java.util.function.Function<String[], String> note = values -> StopCall.note(java.util.Arrays.stream(values).map(value -> {
            com.gdamiens.website.client.siri.CallNote callNote = new com.gdamiens.website.client.siri.CallNote();
            callNote.setValue(value);
            return callNote;
        }).toList());

        assertThat(note.apply(new String[]{"BUS ESTIME DANS"})).isNull();
        assertThat(note.apply(new String[]{"PROCHAIN PASSAGE DANS :"})).isNull();
        assertThat(note.apply(new String[]{"Bus estimé"})).isNull();
        // Whole messages kept, the fragment beside them left out
        assertThat(note.apply(new String[]{"DERNIER PASSAGE", "BUS ESTIME DANS"})).isEqualTo("DERNIER PASSAGE");
        assertThat(note.apply(new String[]{"ARRET NON DESSERVI"})).isEqualTo("ARRET NON DESSERVI");
        assertThat(note.apply(new String[]{"Départ estimé dans 5 minutes, voie A"})).isEqualTo("Départ estimé dans 5 minutes, voie A");
    }

    @Test
    void readsTheStatusesWhateverTheirSpellingAndTheDeparturePlatformFirst() {
        String answer = SiriJson.stopMonitoring(List.of(new SiriJson.Visit("C01742", "Marne-la-Vallée", Instant.parse("2026-10-10T08:00:00Z"),
                null, "2", null, null, "Châtelet-Les Halles")))
            .replace("\"ArrivalPlatformName\"", "\"DepartureStatus\":\"\",\"ArrivalStatus\":\"CANCELLED\",\"DeparturePlatformName\":{\"value\":\"3\"},"
                + "\"CallNote\":[{\"value\":\"Arrêt reporté rue Haute\"}],\"ArrivalPlatformName\"");
        StopCall call = StopCall.from(PrimRealtimeClient.SIRI_JSON.readValue(answer, IDFMResponse.class)
            .getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit().getFirst());

        assertThat(call.departureStatus()).isEqualTo("cancelled");
        assertThat(call.arrivalStatus()).isEqualTo("cancelled");
        assertThat(call.platform()).isEqualTo("3");
        assertThat(call.note()).isEqualTo("Arrêt reporté rue Haute");
        assertThat(call.boarding()).isNull();
        assertThat(call.trainLength()).isNull();
    }

    @Test
    void readsSiriLineRefs() {
        assertThat(StopCall.lineId("STIF:Line::C01371:")).isEqualTo("C01371");
        assertThat(StopCall.lineId("C01371")).isEqualTo("C01371");
    }

    private static List<MonitoredStopVisit> visits(SiriJson.Visit visit) {
        return PrimRealtimeClient.SIRI_JSON.readValue(SiriJson.stopMonitoring(List.of(visit)), IDFMResponse.class)
            .getSiri().getServiceDelivery().getStopMonitoringDelivery().getFirst().getMonitoredStopVisit();
    }
}
