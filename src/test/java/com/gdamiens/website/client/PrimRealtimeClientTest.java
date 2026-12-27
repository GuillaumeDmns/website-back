package com.gdamiens.website.client;

import com.gdamiens.website.client.siri.EstimatedTimetableDelivery;
import com.gdamiens.website.client.siri.EstimatedVehicleJourney;
import com.gdamiens.website.client.siri.IDFMResponse;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.configuration.HttpClientConfig;
import com.gdamiens.website.exceptions.PrimUnavailableException;
import com.gdamiens.website.supervision.Availability;
import com.gdamiens.website.support.FakeServer;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.SiriJson;
import com.gdamiens.website.support.SiriJson.Call;
import com.gdamiens.website.support.SiriJson.Journey;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** The whole network's estimated-timetable, split by line as it is read */
class PrimRealtimeClientTest {

    private final Instant now = Instant.parse("2026-11-22T18:00:00Z");

    private Journey journey(String id, String lineId) {
        return new Journey(id, lineId, "Nation", null, null, List.of(new Call("IDFM:3001", now, now.plusSeconds(60))));
    }

    private static Map<String, byte[]> split(String answer) {
        return read(answer).lines();
    }

    private static PrimRealtimeClient.NetworkJourneys read(String answer) {
        return PrimRealtimeClient.splitByLine(new ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsWhenTheNetworkWasAnsweredAndRenewed() {
        String answer = SiriJson.estimatedTimetable(List.of(journey("M1-1", "C01371"), journey("M1-2", "C01371")))
            .replaceFirst("\\{\"EstimatedTimetableDelivery\"", "{\"ResponseTimestamp\":\"2026-12-12T17:51:24.068Z\",\"EstimatedTimetableDelivery\"")
            .replace("{\"value\":\"M1-1\"}", "{\"value\":\"M1-1\"},\"RecordedAtTime\":\"2026-12-12T17:50:57.000Z\"")
            .replace("{\"value\":\"M1-2\"}", "{\"value\":\"M1-2\"},\"RecordedAtTime\":\"2026-12-12T17:51:01.023Z\"");

        PrimRealtimeClient.NetworkJourneys journeys = read(answer);

        assertThat(journeys.madeAt()).isEqualTo(Instant.parse("2026-12-12T17:51:24.068Z"));
        assertThat(journeys.recordedAt()).isEqualTo(Instant.parse("2026-12-12T17:51:01.023Z"));
        assertThat(journeys.lines()).containsOnlyKeys("C01371");
    }

    @Test
    void saysNothingOfWhenWithoutDates() {
        PrimRealtimeClient.NetworkJourneys journeys = read(SiriJson.estimatedTimetable(List.of(journey("M1-1", "C01371"))));

        assertThat(journeys.madeAt()).isNull();
        assertThat(journeys.recordedAt()).isNull();
    }

    @Test
    void aLineAnsweredWithoutJourneyHasNone() {
        assertThat(lineJourneys("{\"Status\":\"true\",\"EstimatedJourneyVersionFrame\":[{\"EstimatedVehicleJourney\":[]}]}")).isEmpty();
        assertThat(lineJourneys("{\"Status\":\"true\",\"EstimatedJourneyVersionFrame\":[{}]}")).isEmpty();
        assertThat(lineJourneys("{\"Status\":\"true\",\"EstimatedJourneyVersionFrame\":[]}")).isEmpty();
        assertThat(lineJourneys("{\"ResponseTimestamp\":\"2026-12-12T02:51:24.068Z\"}")).isEmpty();
        // PRIM says it failed: not a line without journey
        assertThat(lineJourneys("{\"Status\":\"false\"}")).isNull();
    }

    private static List<EstimatedVehicleJourney> lineJourneys(String delivery) {
        return PrimRealtimeClient.journeys(PrimRealtimeClient.SIRI_JSON.readValue(delivery, EstimatedTimetableDelivery.class));
    }

    @Test
    void groupsTheJourneysByLine() {
        Map<String, byte[]> lines = split(SiriJson.estimatedTimetable(List.of(
            journey("M1-1", "C01371"), journey("RERA-1", "C01742"), journey("M1-2", "C01371"))));

        assertThat(lines).containsOnlyKeys("C01371", "C01742");
        assertThat(PrimRealtimeClient.readJourneys(lines.get("C01371")))
            .extracting(journey -> journey.getDatedVehicleJourneyRef().getValue())
            .containsExactly("M1-1", "M1-2");
        List<EstimatedVehicleJourney> rer = PrimRealtimeClient.readJourneys(lines.get("C01742"));
        assertThat(rer).singleElement().satisfies(journey -> {
            assertThat(journey.getDestinationName()).singleElement().satisfies(name -> assertThat(name.getValue()).isEqualTo("Nation"));
            assertThat(journey.getEstimatedCalls().getEstimatedCall()).singleElement()
                .satisfies(call -> assertThat(call.getExpectedArrivalTime()).isNotNull());
        });
    }

    @Test
    void readsTheNewRealTimePlatformFormat() {
        Map<String, byte[]> lines = split(SiriJson.newPlatform(SiriJson.estimatedTimetable(List.of(journey("RERA-1", "C01742")))));

        assertThat(PrimRealtimeClient.readJourneys(lines.get("C01742"))).singleElement()
            .satisfies(journey -> assertThat(journey.getDestinationName()).singleElement()
                .satisfies(name -> assertThat(name.getValue()).isEqualTo("Nation")));
    }

    @Test
    void anUnknownOrEmptyEnumeratedValueDoesNotFailTheLine() {
        String answer = SiriJson.estimatedTimetable(List.of(journey("M1-1", "C01371"), journey("M1-2", "C01371")))
            .replaceFirst("\"DatedVehicleJourneyRef\"", "\"FirstOrLastJourney\":\"\",\"DatedVehicleJourneyRef\"");
        answer = answer.replace("{\"value\":\"M1-2\"}", "{\"value\":\"M1-2\"},\"FirstOrLastJourney\":\"somethingNew\"");
        assertThat(answer).contains("\"FirstOrLastJourney\":\"\"", "\"FirstOrLastJourney\":\"somethingNew\"");

        assertThat(PrimRealtimeClient.readJourneys(split(answer).get("C01371")))
            .extracting(journey -> journey.getDatedVehicleJourneyRef().getValue(), EstimatedVehicleJourney::getFirstOrLastJourney)
            .containsExactly(tuple("M1-1", null), tuple("M1-2", null));
    }

    @Test
    void emptyOrBareTextTagsDoNotFailTheLine() {
        // IDFM's new platform on 1 December 2026: "ArrivalProximityText": "" failed every journey of the line
        String answer = SiriJson.estimatedTimetable(List.of(journey("L-1", "C01740"), journey("L-2", "C01740")))
            .replaceFirst("\"StopPointRef\"", "\"ArrivalProximityText\":\"\",\"ArrivalPlatformName\":\"\",\"StopPointRef\"")
            .replace("{\"value\":\"L-2\"}", "{\"value\":\"L-2\"},\"OriginRef\":\"\"")
            .replace("\"EstimatedCall\":[{\"StopPointRef\":{\"value\":\"STIF:StopPoint:Q:3001:\"}",
                "\"EstimatedCall\":[{\"ArrivalProximityText\":\"à l'approche\",\"DepartureStopAssignment\":\"\","
                    + "\"StopPointRef\":{\"value\":\"STIF:StopPoint:Q:3001:\"}");
        assertThat(answer).contains("\"ArrivalProximityText\":\"\"", "\"ArrivalProximityText\":\"à l'approche\"");

        List<EstimatedVehicleJourney> journeys = PrimRealtimeClient.readJourneys(split(answer).get("C01740"));
        assertThat(journeys).hasSize(2);
        assertThat(journeys.get(0).getEstimatedCalls().getEstimatedCall().getFirst().getArrivalProximityText()).satisfiesAnyOf(
            text -> assertThat(text).isNull(), text -> assertThat(text.getValue()).isEmpty());
        assertThat(journeys.get(1).getEstimatedCalls().getEstimatedCall().getFirst().getArrivalProximityText().getValue())
            .isEqualTo("à l'approche");
        // Through the client's own answer reading too (one line's estimated-timetable, stop-monitoring)
        IDFMResponse response = PrimRealtimeClient.SIRI_JSON.readValue(answer, IDFMResponse.class);
        assertThat(response.getSiri().getServiceDelivery().getEstimatedTimetableDelivery().getFirst().getEstimatedJourneyVersionFrame()
            .getFirst().getEstimatedVehicleJourney()).hasSize(2);
    }

    @Test
    void leavesOutJourneysWithoutLine() {
        String answer = SiriJson.estimatedTimetable(List.of(journey("M1-1", "C01371"), journey("none", "")));

        assertThat(split(answer)).containsOnlyKeys("C01371");
    }

    @Test
    void anAnswerWithoutJourneysHasNoLine() {
        assertThat(split(SiriJson.estimatedTimetable(List.of()))).isEmpty();
    }

    @Test
    void anAnswerCutOnItsWayIsAnOutage() {
        try (FakeServer prim = FakeServer.start()) {
            Response whole = Response.json(SiriJson.estimatedTimetable(List.of(journey("M1-1", "C01371"), journey("M1-2", "C01371"))));
            PrimCircuitBreaker breaker = new PrimCircuitBreaker(Clock.systemUTC());
            Availability availability = mock(Availability.class);
            PrimRealtimeClient client = client(prim, breaker, availability);
            prim.on("/estimated-timetable", whole);
            assertThat(client.getNetworkVehicleJourneys().lines()).containsOnlyKeys("C01371");
            verify(availability).record(eq("prim:ESTIMATED_TIMETABLE"), eq(true), anyLong());

            // The whole network's, read as it comes, or a line's, by RestTemplate; or its end lost without a word
            prim.on("/estimated-timetable", whole.cutHalfway());
            assertThatThrownBy(client::getNetworkVehicleJourneys).isInstanceOf(PrimUnavailableException.class);
            assertThatThrownBy(() -> client.getEstimatedVehicleJourneys("C01371")).isInstanceOf(PrimUnavailableException.class);
            prim.on("/estimated-timetable", Response.json(new String(whole.body(), StandardCharsets.UTF_8).substring(0, 200)));
            assertThatThrownBy(client::getNetworkVehicleJourneys).isInstanceOf(PrimUnavailableException.class);
            assertThatThrownBy(() -> client.getEstimatedVehicleJourneys("C01371")).isInstanceOf(PrimUnavailableException.class);
            verify(availability, times(4)).record(eq("prim:ESTIMATED_TIMETABLE"), eq(false), anyLong());

            // The fifth one in a row opens the circuit: PRIM isn't called anymore
            assertThatThrownBy(client::getNetworkVehicleJourneys).isInstanceOf(PrimUnavailableException.class);
            int calls = prim.requests("/estimated-timetable").size();
            assertThatThrownBy(client::getNetworkVehicleJourneys).isInstanceOf(PrimUnavailableException.class);
            assertThat(prim.requests("/estimated-timetable")).hasSize(calls);
        }
    }

    @Test
    void aWholeAnswerThatCannotBeReadIsAnAnswer() {
        try (FakeServer prim = FakeServer.start()) {
            Availability availability = mock(Availability.class);
            PrimRealtimeClient client = client(prim, new PrimCircuitBreaker(Clock.systemUTC()), availability);

            prim.on("/estimated-timetable", Response.json("{\"Siri\":{\"ServiceDelivery\":{\"EstimatedTimetableDelivery\":12}}}"));
            assertThatThrownBy(() -> client.getEstimatedVehicleJourneys("C01371")).isNotInstanceOf(PrimUnavailableException.class);
            prim.on("/estimated-timetable", Response.json("{\"Siri\": nonsense}"));
            assertThatThrownBy(client::getNetworkVehicleJourneys).isNotInstanceOf(PrimUnavailableException.class);

            verify(availability, times(2)).record(eq("prim:ESTIMATED_TIMETABLE"), eq(true), anyLong());
        }
    }

    private static PrimRealtimeClient client(FakeServer prim, PrimCircuitBreaker breaker, Availability availability) {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getUrls().setPrim(prim.url());
        PrimRealtimeClient client = new PrimRealtimeClient(properties, new ApiQuota(properties, Clock.systemUTC()), breaker,
            new HttpClientConfig().httpClient());
        client.setAvailability(availability);
        return client;
    }
}
