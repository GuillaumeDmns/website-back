package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimAnswer;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.client.siri.EstimatedVehicleJourney;
import com.gdamiens.website.client.siri.IDFMResponse;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.PastCall;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleCall;
import com.gdamiens.website.controller.object.v2.VehicleRun;
import com.gdamiens.website.exceptions.PrimUnavailableException;
import com.gdamiens.website.exceptions.QuotaExceededException;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledCallRow;
import com.gdamiens.website.support.MutableClock;
import com.gdamiens.website.support.SiriJson;
import com.gdamiens.website.support.SiriJson.Call;
import com.gdamiens.website.support.SiriJson.Journey;
import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Where vehicles are placed, on a Transilien-like line whose two branches (from W and from N) merge at M before
 * Paris, and a metro-like line followed stop by stop
 */
class VehicleServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String TRAIN_LINE = "C09001";

    private static final String METRO_LINE = "C09002";

    // Stop areas of the train line, named after their quay number (quay IDFM:1 is in stop area IDFM:80001)
    private static final StopRef W1 = stop(1, "W1");
    private static final StopRef W2 = stop(2, "W2");
    private static final StopRef M = stop(3, "M");
    private static final StopRef A = stop(4, "A");
    private static final StopRef P = stop(5, "Paris");
    private static final StopRef N1 = stop(6, "N1");
    private static final StopRef N2 = stop(7, "N2");

    // The metro line
    private static final StopRef S1 = stop(11, "S1");
    private static final StopRef S2 = stop(12, "S2");
    private static final StopRef S3 = stop(13, "S3");
    private static final StopRef S4 = stop(14, "S4");
    private static final StopRef S5 = stop(15, "S5");

    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    private final LocalDate today = now.atZone(ParisTime.ZONE).toLocalDate();

    private final PrimRealtimeClient prim = mock(PrimRealtimeClient.class);

    private final NetworkService networkService = mock(NetworkService.class);

    private final NetworkRepository networkRepository = mock(NetworkRepository.class);

    private final TrafficService trafficService = mock(TrafficService.class);

    private final List<ScheduledCallRow> schedule = new ArrayList<>();

    private final List<ScheduledCallRow> metroSchedule = new ArrayList<>();

    private final MutableClock clock = new MutableClock(Instant.now());

    private final VehiclePacing pacing = new VehiclePacing(new ApiQuota(new ApplicationProperties(), clock), clock, new ApplicationProperties());

    private final NetworkVehicleFeed networkFeed = new NetworkVehicleFeed(prim, pacing, clock, new ApplicationProperties(), new TaskJournal(clock));

    private final VehicleService service = new VehicleService(prim, networkService, networkRepository, trafficService, pacing, networkFeed, clock);

    @BeforeEach
    void network() {
        when(networkService.getLineDetail(TRAIN_LINE)).thenReturn(Optional.of(new LineDetail(line(TRAIN_LINE, TransportMode.TRANSILIEN), List.of(
            new LineDirection(0, List.of(branch(W1, W2, M, A, P), branch(N1, N2, M, A, P)))))));
        when(networkService.getLineDetail(METRO_LINE)).thenReturn(Optional.of(new LineDetail(line(METRO_LINE, TransportMode.METRO), List.of(
            new LineDirection(0, List.of(branch(S1, S2, S3, S4, S5))), new LineDirection(1, List.of(branch(S5, S4, S3, S2, S1)))))));
        when(networkRepository.findStopAreasOfQuays(any())).thenAnswer(invocation -> {
            Map<String, String> stopAreas = new HashMap<>();
            for (Object quayId : (Iterable<?>) invocation.getArgument(0)) {
                String id = quayId.toString();
                if (id.matches("IDFM:\\d+")) {
                    stopAreas.put(id, "IDFM:8" + "%04d".formatted(Integer.parseInt(id.substring("IDFM:".length()))));
                }
            }
            return stopAreas;
        });
        when(networkRepository.findScheduledCalls(eq("IDFM:" + TRAIN_LINE), any()))
            .thenAnswer(invocation -> today.equals(invocation.getArgument(1)) ? schedule : List.of());
        when(networkRepository.findScheduledCalls(eq("IDFM:" + METRO_LINE), any())).thenReturn(metroSchedule);
        when(trafficService.getClosedStops(anyString())).thenReturn(Set.of());
    }

    @Test
    void completesARunWithTheStopsTheRealTimeDoesntGiveYet() {
        // The metro 1 at its La Défense terminus: the RATP gives that stop alone. Esplanade is closed.
        List<StopRef> stops = java.util.stream.Stream.of("D", "E", "P", "N", "C")
            .map(id -> new StopRef(id, "Stop " + id, 48.89, 2.24)).toList();
        LineDetail metro = new LineDetail(line("C01371", TransportMode.METRO), List.of(
            new LineDirection(0, List.of(new LineBranch("Stop C", 10, stops, List.of()))),
            new LineDirection(1, List.of(new LineBranch("Stop D", 10, stops.reversed(), List.of())))));
        Map<String, String> names = Map.of("D", "La Défense", "E", "Esplanade", "P", "Pont de Neuilly", "N", "Les Sablons", "C", "Château");
        Map<String, Duration> rides = Map.of("D>E", Duration.ofSeconds(90), "E>P", Duration.ofSeconds(80), "P>N", Duration.ofSeconds(70));
        Instant at = Instant.parse("2026-12-05T17:05:00Z");
        List<VehicleCall> next = List.of(new VehicleCall("D", "La Défense", at, at.plusSeconds(60), null, null));

        List<VehicleCall> completed = VehicleService.completed(next, metro, null, "C", null, rides, Set.of("E"), names);

        // From its departure, ride after ride, Esplanade skipped; none past the ride the schedule doesn't know (N > C)
        assertThat(completed).extracting(VehicleCall::stopId).containsExactly("D", "P", "N");
        assertThat(completed.get(1).expectedAt()).isEqualTo(at.plusSeconds(60 + 90 + 80));
        assertThat(completed.get(1).stopName()).isEqualTo("Pont de Neuilly");
        assertThat(completed.get(1).estimated()).isTrue();
        assertThat(completed.getFirst().estimated()).isNull();
        // The other way's branch is the one serving its calls then its destination
        assertThat(VehicleService.completed(List.of(new VehicleCall("P", "Pont de Neuilly", at, null, null, null)), metro, null, "D", null,
            Map.of("P>E", Duration.ofSeconds(80), "E>D", Duration.ofSeconds(90)), Set.of(), names))
            .extracting(VehicleCall::stopId).containsExactly("P", "E", "D");
        // At its destination already, or given whole: as it is
        assertThat(VehicleService.completed(next, metro, null, "D", null, rides, Set.of(), names)).isEqualTo(next);
        assertThat(VehicleService.completed(List.of(), metro, null, "C", null, rides, Set.of(), names)).isEmpty();
        // A vehicle followed stop by stop: its destination by name, else nothing added
        assertThat(VehicleService.completed(next, metro, null, null, "Stop N", rides, Set.of(), names))
            .extracting(VehicleCall::stopId).containsExactly("D", "E", "P", "N");
        assertThat(VehicleService.completed(next, metro, null, null, "Nowhere", rides, Set.of(), names)).isEqualTo(next);
    }

    @Test
    void aTrainComesFromTheBranchOfItsScheduledTrip() {
        // Two trains reach M at the same time, one from each branch: the train number tells this one comes from N
        trip("T-W", "123999", W1, -6, W2, -2, M, 2, A, 5, P, 9);
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.branch()).isEqualTo(1);
        assertThat(vehicle.fromStopId()).isEqualTo(N2.id());
        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        // Two minutes left of the four from N2
        assertThat(vehicle.progress()).isCloseTo(0.5, within(0.02));
    }

    @Test
    void theNetworkSnapshotServesTheLinesItHas() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network(Map.of(TRAIN_LINE,
            networkJson(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9))))));
        networkFeed.read();

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));
        service.getVehicles(TRAIN_LINE);

        assertThat(vehicle.id()).isEqualTo("SNCF-1");
        assertThat(vehicle.fromStopId()).isEqualTo(W2.id());
        verify(prim, never()).getEstimatedVehicleJourneys(anyString());
    }

    @Test
    void theDeparturesMeasuredAtAStopComeFromTheNetworkSnapshot() {
        // The train left N1 a minute late, three minutes ago; the other one hasn't left N1 yet
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(
            train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)),
            train("SNCF-2", "123459", call(N1, 4), call(M, 12), call(A, 15), call(P, 19)))));
        ObjectNode recorded = ((ObjectNode) journeys(root).get(0)).putObject("RecordedCalls").putArray("RecordedCall").addObject();
        recorded.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
        recorded.put("AimedDepartureTime", at(-4).toString());
        recorded.put("ActualDepartureTime", at(-3).toString());
        when(prim.getNetworkVehicleJourneys()).thenReturn(network(Map.of(TRAIN_LINE, JSON.writeValueAsBytes(journeys(root)))));
        networkFeed.read();

        assertThat(service.getDeparted(TRAIN_LINE, N1.id())).singleElement().satisfies(departed -> {
            assertThat(departed.trainNumber()).isEqualTo("123457");
            assertThat(departed.aimedTime()).isEqualTo(at(-4));
            assertThat(departed.leftAt()).isEqualTo(at(-3));
            assertThat(departed.destination()).isEqualTo("Paris");
        });
        assertThat(service.getDeparted(TRAIN_LINE, M.id())).isEmpty();
        verify(prim, never()).getEstimatedVehicleJourneys(anyString());
    }

    @Test
    void withoutTheNetworkSnapshotTheDeparturesMeasuredComeFromTheLineItsVehiclesArePlacedFrom() {
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)))));
        ObjectNode recorded = ((ObjectNode) journeys(root).get(0)).putObject("RecordedCalls").putArray("RecordedCall").addObject();
        recorded.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
        recorded.put("ActualDepartureTime", at(-3).toString());
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null));

        assertThat(service.getDeparted(TRAIN_LINE, N1.id())).singleElement()
            .satisfies(departed -> assertThat(departed.leftAt()).isEqualTo(at(-3)));
        service.getVehicles(TRAIN_LINE);

        // One request for both, paced as its vehicles'
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void anOlderAnswerOfTheLineDoesNotTakeItsVehiclesBack() {
        Instant made = Instant.parse("2026-12-12T17:51:24Z");
        PrimAnswer<List<EstimatedVehicleJourney>> latest = new PrimAnswer<>(journeysOf(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9))), made);
        PrimAnswer<List<EstimatedVehicleJourney>> older = new PrimAnswer<>(journeysOf(train("SNCF-0", "123455", call(M, 2), call(A, 5), call(P, 9))),
            made.minusSeconds(98));
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(latest, older);

        service.getVehicles(TRAIN_LINE);
        service.onGtfsImported();

        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("SNCF-1");
        verify(prim, times(2)).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void aLineWithoutAnyJourneyIsAskedAgainAfterFiveMinutes() {
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(List.of(), null));

        for (int seconds = 0; seconds < 300; seconds += 31) {
            assertThat(service.getVehicles(TRAIN_LINE)).isEmpty();
            // The apps wait as long
            assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LONGEST.minusSeconds(seconds));
            clock.advance(Duration.ofSeconds(31));
        }
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);

        // Its first vehicle of the day: followed as closely as any other
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));
        assertThat(service.getVehicles(TRAIN_LINE)).hasSize(1);
        assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LINE_SHORTEST);
        clock.advance(Duration.ofSeconds(32));
        service.getVehicles(TRAIN_LINE);
        verify(prim, times(3)).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void aLineWhoseAnswerIsRefusedOrUnreadableHasNoVehiclesUntilTheNextOne() {
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenThrow(new HttpClientErrorException(HttpStatus.BAD_REQUEST),
            new RestClientException("not the JSON expected"));

        assertThat(service.getVehicles(TRAIN_LINE)).isEmpty();
        // Not asked again at each request
        assertThat(service.getVehicles(TRAIN_LINE)).isEmpty();
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);
        assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LINE_SHORTEST);
        assertThat(reload(TRAIN_LINE)).isEmpty();
    }

    @Test
    void theJourneyOfAnOldAnswerIsNotGivenOncePrimNoLongerAnswers() {
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)))));
        ObjectNode recorded = ((ObjectNode) journeys(root).get(0)).putObject("RecordedCalls").putArray("RecordedCall").addObject();
        recorded.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
        recorded.put("ActualDepartureTime", at(-3).toString());
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null))
            .thenThrow(new PrimUnavailableException("down"));
        assertThat(service.getRun(TRAIN_LINE, null, M.id(), "123457", null)).isPresent();

        // Down for a minute: what it said last still helps
        clock.advance(Duration.ofMinutes(1));
        assertThat(service.getRun(TRAIN_LINE, null, M.id(), "123457", null)).isPresent();
        assertThat(service.getDeparted(TRAIN_LINE, N1.id())).hasSize(1);

        clock.advance(Duration.ofMinutes(5));
        assertThat(service.getRun(TRAIN_LINE, null, M.id(), "123457", null)).isEmpty();
        assertThat(service.getDeparted(TRAIN_LINE, N1.id())).isEmpty();
    }

    @Test
    void aLineNobodyAsksAnymoreIsForgotten() {
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));
        feed(METRO_LINE, metro(call(S2, 1), call(S3, 3)));
        service.getVehicles(TRAIN_LINE);
        assertThat(service.linesKept()).containsExactly(TRAIN_LINE);

        clock.advance(Duration.ofMinutes(10).plusSeconds(1));
        service.getVehicles(METRO_LINE);

        assertThat(service.linesKept()).containsExactly(METRO_LINE);
    }

    @Test
    void aVehicleKeepsItsIdWhenItsLineIsAskedEveryFiveMinutes() {
        // The slowest pace: the journey's ref changed meanwhile, its scheduled start and destination did not
        trip("T-N", "123457", N1, -6, N2, -2, M, 8, A, 11, P, 15);
        feed(train("REF-1", null, call(M, 8), call(A, 11), call(P, 15)),
            journey -> journey.put("OriginAimedDepartureTime", at(-6).toString()));
        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("REF-1");

        clock.advance(VehiclePacing.LONGEST.plusSeconds(1));
        feed(train("REF-2", null, call(M, 8), call(A, 11), call(P, 15)),
            journey -> journey.put("OriginAimedDepartureTime", at(-6).toString()));

        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("REF-1");
    }

    @Test
    void aLineWhoseVehiclesAreMissingFromOneAnswerIsAskedAgainAsSoon() {
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));
        service.getVehicles(TRAIN_LINE);
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(List.of(), null));

        assertThat(reload(TRAIN_LINE)).hasSize(1);

        assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LINE_SHORTEST);
    }

    @Test
    void aLinePrimDidNotAnswerForIsTriedAgainAsSoon() {
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(List.of(), null))
            .thenThrow(new PrimUnavailableException("down"), new QuotaExceededException("used up", QuotaExceededException.QUOTA_EXHAUSTED));
        service.getVehicles(TRAIN_LINE);

        assertThat(reload(TRAIN_LINE)).isEmpty();
        assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LINE_SHORTEST);
        assertThat(reload(TRAIN_LINE)).isEmpty();
        assertThat(service.freshFor(TRAIN_LINE)).contains(VehiclePacing.LINE_SHORTEST);
    }

    @Test
    void aRunNotFoundForWantOfTheGuestsShareSaysSo() {
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE))
            .thenThrow(new QuotaExceededException("used up", QuotaExceededException.GUEST_QUOTA_EXHAUSTED));

        assertThat(service.getVehicles(TRAIN_LINE)).isEmpty();
        assertThatThrownBy(() -> service.getRun(TRAIN_LINE, null, M.id(), "123457", null)).isInstanceOf(QuotaExceededException.class);
    }

    @Test
    void aVehicleIsGivenWhereItIsNowNotWhereItWasWhenLoaded() {
        Instant loaded = Instant.parse("2026-12-12T17:51:00Z");
        Vehicle halfway = vehicleAt(0.5, loaded.plusSeconds(60));

        // Half of its two minutes done at the load: 30 s later, three quarters
        assertThat(VehicleService.progressAt(halfway, loaded, loaded)).isCloseTo(0.5, within(0.001));
        assertThat(VehicleService.progressAt(halfway, loaded, loaded.plusSeconds(30))).isCloseTo(0.75, within(0.001));
        assertThat(VehicleService.progressAt(halfway, loaded, loaded.plusSeconds(90))).isEqualTo(1);
        // Waiting at the first stop: nowhere else
        assertThat(VehicleService.progressAt(new Vehicle("v", null, "Paris", 0, 0, null, M.id(), "M", 1, loaded.plusSeconds(60), null, List.of(),
            false, null, null, null), loaded, loaded.plusSeconds(30))).isEqualTo(1);
    }

    private static Vehicle vehicleAt(double progress, Instant expectedAt) {
        return new Vehicle("v", null, "Paris", 0, 0, N2.id(), M.id(), "M", progress, expectedAt, null, List.of(), false, null, null, null);
    }

    private static List<EstimatedVehicleJourney> journeysOf(SiriJson.Journey... journeys) {
        return parse(JSON.readTree(SiriJson.estimatedTimetable(List.of(journeys))));
    }

    @Test
    void aLineMissingFromTheNetworkSnapshotIsAskedAlone() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network(Map.of(METRO_LINE, networkJson())));
        networkFeed.read();
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("SNCF-1");
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void aNetworkSnapshotOverTwoMinutesOldIsNotUsed() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network(Map.of(TRAIN_LINE, networkJson())));
        networkFeed.read();
        clock.advance(Duration.ofSeconds(121));
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("SNCF-1");
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void withoutScheduledTripTheTrainTakesTheStopBeforeOnTheFirstBranch() {
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.branch()).isZero();
        assertThat(vehicle.fromStopId()).isEqualTo(W2.id());
    }

    @Test
    void aDirectTrainComesFromTheLastStopItServed() {
        // Known by its mission code only: its scheduled times (aimed) match a trip skipping W2 and A; a minute late
        trip("T-OMNIBUS", null, W1, 1, W2, 5, M, 9, A, 12, P, 16);
        trip("T-DIRECT", null, W1, -5, M, 3, P, 11);
        feed(train("SNCF-2", "SEPT", call(M, 3, 4), call(P, 11, 12)));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.branch()).isZero();
        assertThat(vehicle.fromStopId()).isEqualTo(W1.id());
        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        // Four minutes left of its eight-minute ride from W1, delay included
        assertThat(vehicle.progress()).isCloseTo(0.5, within(0.02));
        assertThat(vehicle.delaySeconds()).isEqualTo(60);
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("M", "Paris");
    }

    @Test
    void aTrainIsNamedByItsJourneyPatternNameOnTheNewRealTimePlatform() {
        // IDFM's new platform gives the mission code in JourneyPatternName, no more in JourneyNote
        trip("T-DIRECT", null, W1, -5, M, 3, P, 11);
        feed(train("SNCF-2", null, call(M, 3, 4), call(P, 11, 12)),
            journey -> journey.putObject("JourneyPatternName").put("value", "SEPT"));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.name()).isEqualTo("SEPT");
        assertThat(vehicle.fromStopId()).isEqualTo(W1.id());
    }

    @Test
    void theCallsAlreadyMadeWinOverTheSchedule() {
        // The schedule says N2, the real time says it left N1 three minutes ago
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)), journey -> {
            ObjectNode recorded = journey.putObject("RecordedCalls").putArray("RecordedCall").addObject();
            recorded.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
            recorded.put("Order", 1);
            recorded.put("AimedDepartureTime", at(-6).toString());
            recorded.put("ActualDepartureTime", at(-3).toString());
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.branch()).isEqualTo(1);
        assertThat(vehicle.fromStopId()).isEqualTo(N1.id());
        assertThat(vehicle.progress()).isCloseTo(0.6, within(0.02));
        // As measured
        assertThat(vehicle.leftAt()).isEqualTo(at(-3));
    }

    @Test
    void onIdfmsNewPlatformCallsGiveTheirZoneAndTheirQuayAndTheCallsMadeOnlyTheirZone() {
        // As on line L on 1 December 2026: StopPointRef is the call's zone (STIF:StopArea:SP:<id>:), its quay is in its
        // stop assignments, and the calls already made only give their zone. Zone 3 here is N1's zone: the same number
        // as M's quay, never taken for it.
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        trip("T-N2", "123459", N1, 1, N2, 5, M, 9, A, 12, P, 16);
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(
            train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)),
            // The next train, still to leave N1: its call there tells N1's zone
            train("SNCF-2", "123459", call(N1, 1), call(N2, 5), call(M, 9), call(A, 12), call(P, 16)))));
        Map<StopRef, Integer> zones = Map.of(N1, 3, N2, 907, M, 903, A, 904, P, 905);
        for (JsonNode journey : journeys(root)) {
            for (JsonNode node : journey.path("EstimatedCalls").path("EstimatedCall")) {
                ObjectNode call = (ObjectNode) node;
                String quay = call.path("StopPointRef").path("value").asString();
                StopRef stop = zones.keySet().stream().filter(s -> quay.equals("STIF:StopPoint:Q:" + quayOf(s).substring(5) + ":"))
                    .findFirst().orElseThrow();
                call.putObject("StopPointRef").put("value", "STIF:StopArea:SP:" + zones.get(stop) + ":");
                call.putObject("ArrivalStopAssignment").putObject("ExpectedQuayRef").put("value", quay);
                call.putObject("DepartureStopAssignment").putObject("ExpectedQuayRef").put("value", quay);
            }
            ((ObjectNode) journey).putObject("DestinationRef").put("value", "STIF:StopArea:SP:905:");
        }
        ObjectNode first = (ObjectNode) journeys(root).get(0);
        ObjectNode recorded = first.putObject("RecordedCalls").putArray("RecordedCall").addObject();
        recorded.putObject("StopPointRef").put("value", "STIF:StopArea:SP:3:");
        recorded.put("Order", 1);
        recorded.put("AimedDepartureTime", at(-6).toString());
        recorded.put("ActualDepartureTime", at(-3).toString());
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null));

        Vehicle vehicle = service.getVehicles(TRAIN_LINE).stream().filter(v -> v.id().equals("SNCF-1")).findFirst().orElseThrow();

        // N1 as the calls made say (not N2 as the schedule would, nor M by quay 3), the next stops by their quays
        assertThat(vehicle.fromStopId()).isEqualTo(N1.id());
        assertThat(vehicle.leftAt()).isEqualTo(at(-3));
        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("M", "A", "Paris");
        assertThat(vehicle.destination()).isEqualTo("Paris");
    }

    @Test
    void aTrainsPlatformsMissingFromTheGtfsAreItsStations() {
        // As on line L on 2 December 2026: each call's quay is a platform (STIF:StopPoint:Q:471815:) that the GTFS
        // doesn't have, its zone the station's monomodal stop place (IDFM:monomodalStopPlace:47923) that it has. Every
        // stop must stay, not only the terminus.
        doAnswer(invocation -> {
            Map<String, String> stopAreas = new HashMap<>();
            for (Object id : (Iterable<?>) invocation.getArgument(0)) {
                // monomodalStopPlace:90<quay> is the station of quay <quay>
                if (id.toString().matches("IDFM:monomodalStopPlace:90\\d+")) {
                    int quay = Integer.parseInt(id.toString().substring("IDFM:monomodalStopPlace:90".length()));
                    stopAreas.put(id.toString(), "IDFM:8" + "%04d".formatted(quay));
                }
            }
            return stopAreas;
        }).when(networkRepository).findStopAreasOfQuays(any());
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)), journey -> {
            for (JsonNode node : journey.path("EstimatedCalls").path("EstimatedCall")) {
                ObjectNode call = (ObjectNode) node;
                String quay = call.path("StopPointRef").path("value").asString().replaceAll("\\D", "");
                call.putObject("StopPointRef").put("value", "STIF:StopArea:SP:90" + quay + ":");
                call.putObject("DepartureStopAssignment").putObject("ExpectedQuayRef").put("value", "STIF:StopPoint:Q:47" + quay + ":");
            }
            journey.putObject("DestinationRef").put("value", "STIF:StopArea:SP:905:");
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("M", "A", "Paris");
    }

    @Test
    void aJourneyGivenByTwoProducersIsOneVehicleFollowedByTheOneRecordedLast() {
        // As on line L on 2 December 2026: the train under SNCF:VehicleJourney::<id> (followed now) and under
        // SNCF_MAGENTA_PRD:VehicleJourney::<id> (its schedule loaded in the night, never updated, behind)
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(
            train("SNCF_MAGENTA_PRD:VehicleJourney::5b9bc12f:LOC", "123457", call(N2, -2), call(M, 2), call(A, 5), call(P, 9)),
            train("SNCF:VehicleJourney::5b9bc12f:LOC", "123457", call(A, 5), call(P, 9)))));
        ((ObjectNode) journeys(root).get(0)).put("RecordedAtTime", at(-600).toString());
        ((ObjectNode) journeys(root).get(1)).put("RecordedAtTime", at(-1).toString());
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.id()).isEqualTo("SNCF:VehicleJourney::5b9bc12f:LOC");
        assertThat(vehicle.toStopId()).isEqualTo(A.id());
    }

    @Test
    void aDeparturesTrainIsFoundByItsNumberWithTheStationsItServedAsMeasured() {
        // As on line L on 2 December 2026: the calls already made come with their measured times and platforms, their
        // zone only, and an Order that doesn't follow the next calls' (not used); the other train has another number
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2, 3), call(A, 5, 6), call(P, 9, 10)), journey -> {
            ArrayNode recorded = journey.putObject("RecordedCalls").putArray("RecordedCall");
            ObjectNode n2 = recorded.addObject();
            n2.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:7:");
            n2.put("Order", 9);
            n2.put("AimedArrivalTime", at(-3).toString());
            n2.put("ActualArrivalTime", at(-2).toString());
            n2.put("AimedDepartureTime", at(-2).toString());
            n2.put("ActualDepartureTime", at(-1).toString());
            n2.putObject("DeparturePlatformName").put("value", "2");
            ObjectNode n1 = recorded.addObject();
            n1.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
            n1.put("Order", 5);
            n1.put("AimedDepartureTime", at(-6).toString());
            n1.put("ActualDepartureTime", at(-6).toString());
            // A stop it didn't make
            ObjectNode skipped = recorded.addObject();
            skipped.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:1:");
            skipped.put("AimedDepartureTime", at(-8).toString());
            skipped.put("DepartureStatus", "cancelled");
        });

        VehicleRun run = service.getRun(TRAIN_LINE, null, M.id(), "123457", at(2)).orElseThrow();

        assertThat(run.id()).isEqualTo("SNCF-1");
        assertThat(run.trainNumber()).isEqualTo("123457");
        assertThat(run.destination()).isEqualTo("Paris");
        assertThat(run.past()).extracting(PastCall::stopName).containsExactly("N1", "N2");
        assertThat(run.past().get(1)).satisfies(n2 -> {
            assertThat(n2.measured()).isTrue();
            assertThat(n2.arrival()).isEqualTo(at(-2));
            assertThat(n2.departure()).isEqualTo(at(-1));
            assertThat(n2.delaySeconds()).isEqualTo(60);
            assertThat(n2.platform()).isEqualTo("2");
        });
        assertThat(run.past().getFirst().delaySeconds()).isZero();
        assertThat(run.next()).extracting(VehicleCall::stopName).containsExactly("M", "A", "Paris");
        assertThat(run.vehicle()).isNotNull();
        assertThat(run.vehicle().fromStopId()).isEqualTo(N2.id());
        assertThat(service.getRun(TRAIN_LINE, null, M.id(), "999999", at(2))).isEmpty();
        // Read from the line's vehicles' load: no request of its own
        verify(prim).getEstimatedVehicleJourneys(TRAIN_LINE);
    }

    @Test
    void aDepartureWithoutNumberIsTheJourneyScheduledThenAtTheStop() {
        // RATP-like: no train number, no calls already made; the call at M scheduled in 3 min (expected in 4)
        feed(train("RATP-1", null, call(M, 3, 4), call(A, 6, 7), call(P, 10, 11)));

        VehicleRun run = service.getRun(TRAIN_LINE, null, M.id(), null, at(3)).orElseThrow();

        assertThat(run.id()).isEqualTo("RATP-1");
        assertThat(run.past()).isEmpty();
        assertThat(run.next()).extracting(VehicleCall::stopName).containsExactly("M", "A", "Paris");
        // Scheduled at another time, or not at that stop
        assertThat(service.getRun(TRAIN_LINE, null, M.id(), null, at(6))).isEmpty();
        assertThat(service.getRun(TRAIN_LINE, null, N1.id(), null, at(3))).isEmpty();
    }

    @Test
    void aVehicleOfTheLineGivesItsJourneyAndItsNextCallsGoneByAreServed() {
        // The call at M expected a minute ago, not recorded yet: passed as far as its times say
        trip("T-N", "123457", N1, -6, N2, -2, M, -1, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, -1), call(A, 5), call(P, 9)));

        VehicleRun run = service.getRun(TRAIN_LINE, "SNCF-1", null, null, null).orElseThrow();

        assertThat(run.past()).singleElement().satisfies(m -> {
            assertThat(m.stopName()).isEqualTo("M");
            assertThat(m.measured()).isFalse();
            assertThat(m.arrival()).isEqualTo(at(-1));
        });
        assertThat(run.next()).extracting(VehicleCall::stopName).containsExactly("A", "Paris");
        assertThat(service.getRun(TRAIN_LINE, "SNCF-2", null, null, null)).isEmpty();
    }

    /** The call already made at N1, scheduled 6 min ago, measured leaving it [left] min from now */
    private Consumer<ObjectNode> leftN1(int left) {
        return journey -> {
            ObjectNode recorded = journey.putObject("RecordedCalls").putArray("RecordedCall").addObject();
            recorded.putObject("StopPointRef").put("value", "STIF:StopPoint:Q:6:");
            recorded.put("AimedDepartureTime", at(-6).toString());
            recorded.put("ActualDepartureTime", at(left).toString());
        };
    }

    @Test
    void aTrainLateAtItsLastStopIsNotPastTheNextOneItIsSaidOnTimeAt() {
        // Left N1 4 min late, 2 min ago; said on time at N2, a minute ago, where it isn't recorded
        trip("T-N", "123457", N1, -6, N2, -1, M, 2, A, 5, P, 9);
        feed(train("B-1", "123457", call(N2, -1), call(M, 2), call(A, 5, 10), call(P, 9)), leftN1(-2));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.fromStopId()).isEqualTo(N1.id());
        assertThat(vehicle.toStopId()).isEqualTo(N2.id());
        assertThat(vehicle.delaySeconds()).isEqualTo(240);
        // The delay measured on the next ones too, but where the feed says it later still
        assertThat(vehicle.calls()).extracting(VehicleCall::expectedAt).containsExactly(at(3), at(6), at(10), at(13));
        // Its page says the same: N2 not served yet
        VehicleRun run = service.getRun(TRAIN_LINE, "B-1", null, null, null).orElseThrow();
        assertThat(run.past()).extracting(PastCall::stopName).containsExactly("N1");
        assertThat(run.next()).extracting(VehicleCall::stopName).containsExactly("N2", "M", "A", "Paris");
    }

    @Test
    void aTrainLateAtItsLastStopKeepsItsTimesWhileTheyMayBeRight() {
        // Left N1 4 min late; no stop over without it: it may have caught up, as the feed says
        trip("T-N", "123457", N1, -6, N2, 1, M, 4, A, 7, P, 9);
        feed(train("B-1", "123457", call(N2, 1), call(M, 4), call(P, 9)), leftN1(-2));

        assertThat(single(service.getVehicles(TRAIN_LINE)).calls()).extracting(VehicleCall::expectedAt).containsExactly(at(1), at(4), at(9));
    }

    @Test
    void aStopOverOnATrainThatLeftOnTimeIsServed() {
        // Nothing says it is late: recorded a minute after it left, the stop is most likely behind it
        trip("T-N", "123457", N1, -6, N2, -1, M, 2, A, 5, P, 9);
        feed(train("B-1", "123457", call(N2, -1), call(M, 2), call(P, 9)), leftN1(-6));

        assertThat(single(service.getVehicles(TRAIN_LINE)).calls()).extracting(VehicleCall::stopName).containsExactly("M", "Paris");
    }

    @Test
    void aJourneyGivenByTwoProducersIsTheOneFollowed() {
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(
            train("SNCF_MAGENTA_PRD:VehicleJourney::5b9bc12f:LOC", "123457", call(N2, -2), call(M, 2), call(A, 5), call(P, 9)),
            train("SNCF:VehicleJourney::5b9bc12f:LOC", "123457", call(A, 5), call(P, 9)))));
        ((ObjectNode) journeys(root).get(0)).put("RecordedAtTime", at(-600).toString());
        ((ObjectNode) journeys(root).get(1)).put("RecordedAtTime", at(-1).toString());
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null));

        VehicleRun run = service.getRun(TRAIN_LINE, null, A.id(), "123457", at(5)).orElseThrow();

        assertThat(run.id()).isEqualTo("SNCF:VehicleJourney::5b9bc12f:LOC");
        assertThat(run.next()).extracting(VehicleCall::stopName).containsExactly("A", "Paris");
    }

    @Test
    void aJourneyIsReadFromTheNetworkSnapshot() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network(Map.of(TRAIN_LINE, networkJson(train("SNCF-1", "123457", call(M, 2), call(A, 5),
            call(P, 9))))));
        networkFeed.read();

        assertThat(service.getRun(TRAIN_LINE, null, M.id(), "123457", null)).hasValueSatisfying(run ->
            assertThat(run.id()).isEqualTo("SNCF-1"));
        verify(prim, never()).getEstimatedVehicleJourneys(anyString());
    }

    @Test
    void aStopLeftWithoutMeasuredTimeHasNoLeftAt() {
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        assertThat(single(service.getVehicles(TRAIN_LINE)).leftAt()).isNull();
    }

    @Test
    void aTrainWithoutNumberIsTheScheduledTripStartingWhenItsJourneyIsScheduledTo() {
        // Two trips without number reach M, A and Paris at the same times, one from each branch: the journey's
        // scheduled start (OriginAimedDepartureTime) tells it comes from N1
        trip("T-W", null, W1, -6, W2, -2, M, 2, A, 5, P, 9);
        trip("T-N", null, N1, -7, N2, -3, M, 2, A, 5, P, 9);
        feed(train("SNCF-4", null, call(M, 2), call(A, 5), call(P, 9)),
            journey -> journey.put("OriginAimedDepartureTime", at(-7).toString()));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.branch()).isEqualTo(1);
        assertThat(vehicle.fromStopId()).isEqualTo(N2.id());
    }

    @Test
    void aJourneyWhoseRefChangesKeepsItsIdByItsScheduledStart() {
        // As on the T3a: the same journey under another ref at the next load
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("REF-1", null, call(M, 2), call(A, 5), call(P, 9)),
            journey -> journey.put("OriginAimedDepartureTime", at(-6).toString()));
        assertThat(single(service.getVehicles(TRAIN_LINE)).id()).isEqualTo("REF-1");

        feed(train("REF-2", null, call(M, 2), call(A, 5), call(P, 9)),
            journey -> journey.put("OriginAimedDepartureTime", at(-6).toString()));
        Vehicle after = single(reload(TRAIN_LINE));

        assertThat(after.id()).isEqualTo("REF-1");
        assertThat(after.stale()).isFalse();
    }

    @Test
    void aShortTrainIsSaidSoAndAnUnknownPlatformIsNone() {
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)), journey -> {
            journey.putArray("VehicleFeatureRef").add("shortTrain");
            ObjectNode atM = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(0);
            atM.putObject("ArrivalPlatformName").put("value", "unknown");
            ObjectNode atA = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(1);
            atA.putObject("ArrivalPlatformName").put("value", "");
            atA.putObject("DeparturePlatformName").put("value", "B");
            ObjectNode atParis = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(2);
            atParis.putObject("ArrivalPlatformName").put("value", "UNKNOWN");
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.trainLength()).isEqualTo("short");
        assertThat(vehicle.calls()).extracting(VehicleCall::platform).containsExactly(null, "B", null);
    }

    @Test
    void aClosedStopIsNotWhereATrainComesFrom() {
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        when(trafficService.getClosedStops(TRAIN_LINE)).thenReturn(Set.of(N2.id()));
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.fromStopId()).isEqualTo(N1.id());
        assertThat(vehicle.progress()).isCloseTo(0.75, within(0.02));
    }

    @Test
    void aTrainStartingMidBranchWaitsThere() {
        trip("T-M", "124000", M, 2, A, 5, P, 9);
        feed(train("SNCF-3", "124000", call(M, 2), call(A, 5), call(P, 9)));

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.fromStopId()).isNull();
        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        assertThat(vehicle.progress()).isEqualTo(1);
    }

    @Test
    void aTrainStandingAtAStopIsThereUntilItsDeparture() {
        // Arrived at M a minute ago, leaves it in a minute: M stays its next stop, with its departure
        trip("T-N", "123457", N1, -6, N2, -4, M, -1, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, -1), call(A, 5), call(P, 9)), journey -> {
            ObjectNode atM = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(0);
            atM.put("ExpectedDepartureTime", at(1).toString());
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(M.id());
        assertThat(vehicle.progress()).isEqualTo(1);
        assertThat(vehicle.calls().getFirst().departureAt()).isEqualTo(at(1));
        // Arrival and departure the same: no departure told
        assertThat(vehicle.calls().get(1).departureAt()).isNull();
    }

    @Test
    void aCancelledCallIsNotTheNextStop() {
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)), journey -> {
            ObjectNode first = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(0);
            first.put("ArrivalStatus", "cancelled");
            first.put("DepartureStatus", "cancelled");
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(A.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("A", "Paris");
    }

    @Test
    void aStopCancelledOrMissedWhateverTheSpellingIsNotTheNextStop() {
        // The estimated-timetable of IDFM's new platform spells its statuses CANCELLED, MISSED…
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)), journey -> {
            ObjectNode atM = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(0);
            atM.put("ArrivalStatus", "CANCELLED");
            atM.put("DepartureStatus", "");
            ObjectNode atA = (ObjectNode) journey.path("EstimatedCalls").path("EstimatedCall").get(1);
            atA.put("ArrivalStatus", "MISSED");
        });

        Vehicle vehicle = single(service.getVehicles(TRAIN_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(P.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("Paris");
    }

    @Test
    void vehiclesFollowedStopByStopGoThroughClosedStops() {
        // S3 and S4 are closed: no passage there. One train reaches S2 in 1 min then S5 in 5; another waits at S1
        // for 4 min. A made-up journey mixing them (calls out of order on both directions).
        when(trafficService.getClosedStops(METRO_LINE)).thenReturn(Set.of(S3.id(), S4.id()));
        feed(METRO_LINE, new Journey("made-up-A", METRO_LINE, "S5", "IDFM:15", null, List.of(call(S2, 1), call(S1, 4), call(S5, 5))));

        List<Vehicle> vehicles = service.getVehicles(METRO_LINE);

        // Not a second train between S4 and S5
        assertThat(vehicles).singleElement().satisfies(vehicle -> {
            assertThat(vehicle.fromStopId()).isEqualTo(S1.id());
            assertThat(vehicle.toStopId()).isEqualTo(S2.id());
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S2", "S5");
        });
    }

    @Test
    void aTrainMissingFromTheFeedIsKeptForTwoLoads() {
        trip("T-N", "123457", N1, -6, N2, -2, M, 2, A, 5, P, 9);
        feed(train("SNCF-1", "123457", call(M, 2), call(A, 5), call(P, 9)));
        Vehicle seen = single(service.getVehicles(TRAIN_LINE));
        assertThat(seen.stale()).isFalse();
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(List.of(), null));

        for (int load = 1; load <= 2; load++) {
            Vehicle kept = single(reload(TRAIN_LINE));
            assertThat(kept.id()).isEqualTo(seen.id());
            assertThat(kept.stale()).isTrue();
            assertThat(kept.toStopId()).isEqualTo(M.id());
            assertThat(kept.progress()).isGreaterThanOrEqualTo(seen.progress());
        }
    }

    @Test
    void aMissingVehicleIsKeptTwoLoadsAndLongerWhenTheyComeHalfAMinuteApart() {
        Instant now = Instant.parse("2026-12-12T18:00:00Z");

        assertThat(VehicleService.keepsMissing(0, null, now)).isTrue();
        // Loads every minute: gone at the third one
        assertThat(VehicleService.keepsMissing(1, now.minusSeconds(60), now)).isTrue();
        assertThat(VehicleService.keepsMissing(2, now.minusSeconds(120), now)).isFalse();
        // Every 31 s: as long
        assertThat(VehicleService.keepsMissing(2, now.minusSeconds(62), now)).isTrue();
        assertThat(VehicleService.keepsMissing(3, now.minusSeconds(93), now)).isFalse();
    }

    @Test
    void aStrayCallOfAnotherTrainIsLeftOutOfAVehicleJourney() {
        // As on the Métro 8 in November 2026: a call at the line's terminus between two stops in the middle, the
        // passage there of another train
        String ref = "RATP-SIV:VehicleJourney::20261128.76.A.C09002:LOC";
        feed(METRO_LINE, new Journey(ref, METRO_LINE, "S5", "IDFM:15", null,
            List.of(callAt(S1, 20), callAt(S2, 80), callAt(S5, 100), callAt(S3, 140), callAt(S4, 200))));

        Vehicle vehicle = single(service.getVehicles(METRO_LINE));

        // Followed by its journey, not stop by stop
        assertThat(vehicle.id()).isEqualTo(ref);
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S1", "S2", "S3", "S4");
    }

    @Test
    void aVehicleJourneyKeepsItsIdWhenItsTimesJump() {
        // The next load expects it 100 s later everywhere (a signal failure): still the same train, no second one
        String ref = "RATP-SIV:VehicleJourney::20261128.75.A.C09002:LOC";
        feed(METRO_LINE, new Journey(ref, METRO_LINE, "S5", "IDFM:15", null,
            List.of(callAt(S2, 60), callAt(S3, 180), callAt(S5, 190), callAt(S4, 300), callAt(S5, 420))));
        assertThat(single(service.getVehicles(METRO_LINE)).id()).isEqualTo(ref);

        feed(METRO_LINE, new Journey(ref, METRO_LINE, "S5", "IDFM:15", null,
            List.of(callAt(S2, 160), callAt(S3, 280), callAt(S5, 290), callAt(S4, 400), callAt(S5, 520))));
        Vehicle after = single(reload(METRO_LINE));

        assertThat(after.id()).isEqualTo(ref);
        assertThat(after.stale()).isFalse();
        assertThat(after.toStopId()).isEqualTo(S2.id());
    }

    @Test
    void aStrayCallTooSoonForTheStopsBetweenIsLeftOut() {
        // In order on the branch but 10 s before a stop two stops further (the Métro 8's Lourmel 20 s before
        // Richelieu - Drouot): not this train's
        feed(METRO_LINE, new Journey("RATP-1", METRO_LINE, "S5", "IDFM:15", null,
            List.of(callAt(S1, 10), callAt(S3, 20), callAt(S4, 100), callAt(S5, 180))));

        Vehicle vehicle = single(service.getVehicles(METRO_LINE));

        assertThat(vehicle.fromStopId()).isEqualTo(S2.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S3", "S4", "S5");
    }

    @Test
    void aSingleCallGoesTheWayOfItsDestination() {
        // S3 is served both ways: the journey goes to S1
        feed(METRO_LINE, new Journey("RATP-2", METRO_LINE, "S1", quayOf(S1), null, List.of(callAt(S3, 60))));

        Vehicle vehicle = single(service.getVehicles(METRO_LINE));

        assertThat(vehicle.direction()).isEqualTo(1);
        assertThat(vehicle.fromStopId()).isEqualTo(S4.id());
    }

    @Test
    void onALineOfVehicleJourneysEveryStrayCallIsLeftOut() {
        // Four journeys follow the line, one has three calls of other trains: still a train, without them
        List<Journey> journeys = new ArrayList<>();
        for (int k = 0; k < 4; k++) {
            journeys.add(new Journey("RATP-A" + k, METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S4, 30 + 300 * k), callAt(S5, 90 + 300 * k))));
        }
        journeys.add(new Journey("RATP-R", METRO_LINE, "S1", quayOf(S1), null, List.of(callAt(S4, 60), callAt(S2, 70), callAt(S3, 120),
            callAt(S1, 130), callAt(S2, 180), callAt(S3, 200), callAt(S1, 240))));
        feed(METRO_LINE, journeys.toArray(Journey[]::new));

        List<Vehicle> vehicles = service.getVehicles(METRO_LINE);

        assertThat(vehicles).filteredOn(vehicle -> vehicle.id().equals("RATP-R")).singleElement().satisfies(vehicle -> {
            assertThat(vehicle.direction()).isEqualTo(1);
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S4", "S3", "S2", "S1");
        });
    }

    @Test
    void aVehicleJourneyFarFromItsNextStopForItsUsualRideIsNotRunningYet() {
        // A minute from S1 to S2: five minutes from S2, it is still at S1 (the feed's ride to S3 says nothing)
        metroRides(60);
        feed(METRO_LINE, new Journey("RATP-1", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S2, 300), callAt(S3, 600))));

        assertThat(service.getVehicles(METRO_LINE)).isEmpty();
    }

    @Test
    void aSingleCallAtTheTerminusIsNoVehicle() {
        // The next arrivals at S5 as journeys of their own (the Métro 8's 1.A to 4.A at Pointe du Lac)
        feed(METRO_LINE, new Journey("RATP-1", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S3, 30), callAt(S4, 90), callAt(S5, 150))),
            new Journey("RATP-SLOT-1", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S5, 100))),
            new Journey("RATP-SLOT-2", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S5, 230))));

        assertThat(single(service.getVehicles(METRO_LINE)).id()).isEqualTo("RATP-1");
    }

    @Test
    void aJourneyLeftWithItsTerminusIsStillAVehicle() {
        feed(METRO_LINE, new Journey("RATP-1", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S4, 30), callAt(S5, 150))));
        assertThat(single(service.getVehicles(METRO_LINE)).id()).isEqualTo("RATP-1");

        // Next to the next arrival at S5 as a journey of its own
        feed(METRO_LINE, new Journey("RATP-1", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S5, 90))),
            new Journey("RATP-SLOT-2", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S5, 200))));
        Vehicle after = single(reload(METRO_LINE));

        assertThat(after.id()).isEqualTo("RATP-1");
        assertThat(after.stale()).isFalse();
        assertThat(after.toStopId()).isEqualTo(S5.id());
    }

    @Test
    void aVehicleFollowedStopByStopKeepsItsId() {
        when(trafficService.getClosedStops(METRO_LINE)).thenReturn(Set.of(S3.id(), S4.id()));
        feed(METRO_LINE, new Journey("made-up-A", METRO_LINE, "S5", "IDFM:15", null, List.of(call(S2, 1), call(S1, 4), call(S5, 4))));
        Vehicle before = single(service.getVehicles(METRO_LINE));
        assertThat(before.toStopId()).isEqualTo(S2.id());

        // A minute later it has left S2: seen at S5 only, a new vehicle for the feed
        feed(METRO_LINE, new Journey("made-up-B", METRO_LINE, "S5", "IDFM:15", null, List.of(call(S5, 4), call(S1, 4), call(S2, 7))));
        Vehicle after = single(reload(METRO_LINE));

        assertThat(after.fromStopId()).isEqualTo(S2.id());
        assertThat(after.toStopId()).isEqualTo(S5.id());
        assertThat(after.id()).isEqualTo(before.id());
    }

    @Test
    void aVehicleFollowedStopByStopNeverGoesBackInTime() {
        // A train at S1, S2 and S3; the next passage at S4 comes before its passage at S3: the train ahead, missed
        // by S3 (seen on the Métro 3: Havre-Caumartin 19:30, Opéra 19:32, Quatre-Septembre 19:33, Sentier 19:32)
        metroRides(70);
        feed(METRO_LINE, metro(callAt(S1, 30), callAt(S2, 120), callAt(S4, 160), callAt(S3, 180), callAt(S4, 250)), mixedLater());

        List<Vehicle> vehicles = service.getVehicles(METRO_LINE);

        assertThat(vehicles).allSatisfy(VehicleServiceTest::inTimeOrder);
        assertThat(vehicles).anySatisfy(vehicle -> {
            assertThat(vehicle.toStopId()).isEqualTo(S1.id());
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S1", "S2", "S3", "S4");
            assertThat(vehicle.calls().getLast().expectedAt()).isEqualTo(now.plusSeconds(250));
        });
        // The train ahead, between S3 and S4
        assertThat(vehicles).anySatisfy(vehicle -> {
            assertThat(vehicle.fromStopId()).isEqualTo(S3.id());
            assertThat(vehicle.toStopId()).isEqualTo(S4.id());
            assertThat(vehicle.expectedAt()).isEqualTo(now.plusSeconds(160));
        });
    }

    @Test
    void aVehicleFollowedStopByStopDoesNotTakeTheCallsOfTheTrainBehind() {
        // A train reaches S2 in 20 s, S3 misses it; the train behind waits at S1, skipped by S2 (seen on the Métro 3:
        // Porte de Champerret 19:29, then Pereire 19:34, 5 min for a single stop)
        metroRides(70);
        feed(METRO_LINE, metro(callAt(S2, 20), callAt(S1, 150), callAt(S3, 290), callAt(S4, 360)), mixedLater());

        List<Vehicle> vehicles = service.getVehicles(METRO_LINE);

        assertThat(vehicles).hasSize(2);
        assertThat(vehicles).anySatisfy(vehicle -> {
            assertThat(vehicle.toStopId()).isEqualTo(S2.id());
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S2");
        });
        assertThat(vehicles).anySatisfy(vehicle -> {
            assertThat(vehicle.toStopId()).isEqualTo(S1.id());
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S1", "S3", "S4");
        });
    }

    @Test
    void aVehicleFollowedStopByStopKeepsItsIdNotTheOneOfTheVehicleBehind() {
        // Two trains 100 s apart
        metroRides(70);
        feed(METRO_LINE, metro(callAt(S2, 20), callAt(S1, 50), callAt(S3, 90), callAt(S2, 120), callAt(S4, 160), callAt(S3, 190)));
        List<Vehicle> before = service.getVehicles(METRO_LINE);
        Vehicle ahead = before.stream().filter(vehicle -> vehicle.toStopId().equals(S2.id())).findFirst().orElseThrow();
        Vehicle behind = before.stream().filter(vehicle -> vehicle.toStopId().equals(S1.id())).findFirst().orElseThrow();

        // The next load: the first one 40 s late, the one behind 70 s; at S2 the first one is now expected 60 s
        // before the one behind was
        feed(METRO_LINE, metro(callAt(S2, 60), callAt(S1, 120), callAt(S3, 130), callAt(S2, 190), callAt(S4, 200), callAt(S3, 260)));
        List<Vehicle> after = reload(METRO_LINE);

        assertThat(after).filteredOn(vehicle -> !vehicle.stale() && vehicle.toStopId().equals(S2.id())).singleElement()
            .extracting(Vehicle::id).isEqualTo(ahead.id());
        assertThat(after).filteredOn(vehicle -> !vehicle.stale()).extracting(Vehicle::id).doesNotContain(behind.id());
    }

    @Test
    void aVehicleFasterThanTheScheduleBetweenTwoStopsIsShownOnce() {
        // The N52 at Mairie de Levallois (S2) at 02:15:20 and Vaillant-Couturier (S3) at 02:15:48 on 5 December 2026:
        // 28 s for the 60 s of the schedule, taken for two buses, one without Vaillant-Couturier, one with it alone
        metroRides(120, 60, 180, 120);
        feed(METRO_LINE, metro(callAt(S2, 20), callAt(S3, 48), callAt(S4, 228), callAt(S5, 348)), mixedLater());

        Vehicle vehicle = single(service.getVehicles(METRO_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(S2.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S2", "S3", "S4", "S5");
    }

    @Test
    void aVehicleSlowerThanTheScheduleBetweenTwoStopsIsShownOnce() {
        // The 26 at Atlas (S2) at 12:06:24, Buttes Chaumont (S3) at 12:08:44 and Pyrénées - Belleville (S4) at
        // 12:11:13 on 5 December 2026: 140 s for the minute of the schedule, then 149 s for its 3 minutes
        metroRides(120, 60, 180, 120);
        feed(METRO_LINE, metro(callAt(S2, 20), callAt(S3, 160), callAt(S4, 309)), mixedLater());

        Vehicle vehicle = single(service.getVehicles(METRO_LINE));

        assertThat(vehicle.toStopId()).isEqualTo(S2.id());
        assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S2", "S3", "S4");
    }

    @Test
    void theRatpBusesJourneysAreAlwaysPassagesPerStop() {
        // Their journeys mix buses, often with too few calls to look out of order: this one lists a bus at S1 and
        // the bus at S3 half an hour later
        metroRides(70);
        feed(METRO_LINE,
            new Journey("MeC_Bus_PC:VehicleJourney::20261205.6.R.C09002:LOC", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S1, 60), callAt(S3, 1800))),
            new Journey("MeC_Bus_PC:VehicleJourney::20261205.7.R.C09002:LOC", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S2, 30), callAt(S3, 100))));

        List<Vehicle> vehicles = service.getVehicles(METRO_LINE);

        assertThat(vehicles).isNotEmpty().allSatisfy(vehicle -> {
            assertThat(vehicle.id()).doesNotStartWith("MeC_Bus_PC:");
            assertThat(vehicle.calls()).extracting(VehicleCall::stopName).doesNotContainSequence("S1", "S3");
        });
        assertThat(vehicles).anySatisfy(vehicle -> assertThat(vehicle.calls()).extracting(VehicleCall::stopName).containsExactly("S2", "S3"));
    }

    @Test
    void theMetro3IsFollowedStopByStopWithoutGoingBackInTimeNorJumpingToTheTrainBehind() throws Exception {
        // The passages per stop of the Métro 3 on 27 November 2026 at 19:54:06 UTC, with the rides of its schedule
        JsonNode fixture = JSON.readTree(getClass().getResourceAsStream("/prim/metro3-passages.json"));
        String lineId = "C01373";
        List<LineDirection> directions = new ArrayList<>();
        List<ScheduledCallRow> rows = new ArrayList<>();
        List<Journey> journeys = new ArrayList<>();
        // Usual time from the first stop of each direction to each stop
        List<Map<String, Integer>> fromStart = new ArrayList<>();
        for (int d = 0; d < fixture.path("directions").size(); d++) {
            JsonNode stopsNode = fixture.path("directions").get(d).path("stops");
            List<StopRef> stops = new ArrayList<>();
            Map<String, Integer> times = new HashMap<>();
            int seconds = 20 * 3600;
            for (JsonNode stopNode : stopsNode) {
                StopRef stop = stop(stopNode.path("quay").asInt(), stopNode.path("name").asString());
                stops.add(stop);
                times.put(stop.id(), seconds);
                rows.add(new ScheduledCallRow("trip-" + d, null, stop.id(), seconds, seconds));
                seconds += stopNode.path("rideToNext").asInt();
            }
            directions.add(new LineDirection(d, List.of(new LineBranch(stops.getLast().name(), 100, stops, List.of()))));
            fromStart.add(times);
            StopRef terminus = stops.getLast();
            for (int i = 0; i < stops.size(); i++) {
                List<Call> calls = new ArrayList<>();
                for (JsonNode passage : stopsNode.get(i).path("passages")) {
                    calls.add(callAt(stops.get(i), passage.asInt()));
                }
                if (!calls.isEmpty()) {
                    journeys.add(new Journey("made-up-" + d + "-" + i, lineId, terminus.name(), quayOf(terminus), null, calls));
                }
            }
        }
        when(networkService.getLineDetail(lineId)).thenReturn(Optional.of(new LineDetail(line(lineId, TransportMode.METRO), directions)));
        when(networkRepository.findScheduledCalls(eq("IDFM:" + lineId), any())).thenReturn(rows);
        feed(lineId, journeys.toArray(Journey[]::new));

        List<Vehicle> vehicles = service.getVehicles(lineId);

        assertThat(vehicles).hasSizeGreaterThan(15);
        Set<String> passages = new java.util.HashSet<>();
        for (Vehicle vehicle : vehicles) {
            inTimeOrder(vehicle);
            List<VehicleCall> calls = vehicle.calls();
            Map<String, Integer> times = fromStart.get(vehicle.direction());
            for (int k = 1; k < calls.size(); k++) {
                // At most one and a half of the usual ride, and 30 s: the train behind comes minutes later; a passage
                // at a stop whose ride the feed got wrong lies between two of the train's passages that close
                boolean close = closeEnough(calls, times, k - 1, k)
                    || (k + 1 < calls.size() && closeEnough(calls, times, k - 1, k + 1))
                    || (k >= 2 && closeEnough(calls, times, k - 2, k));
                assertThat(close).as("%s to %s", calls.get(k - 1).stopName(), calls.get(k).stopName()).isTrue();
            }
            for (VehicleCall call : calls) {
                assertThat(passages.add(vehicle.direction() + "|" + call.stopId() + "|" + call.expectedAt()))
                    .as("passage at %s at %s taken twice", call.stopName(), call.expectedAt()).isTrue();
            }
        }
    }

    /** From call [from] to call [to] in at most one and a half of the usual ride and 30 s */
    private static boolean closeEnough(List<VehicleCall> calls, Map<String, Integer> times, int from, int to) {
        int usual = times.get(calls.get(to).stopId()) - times.get(calls.get(from).stopId());
        return Duration.between(calls.get(from).expectedAt(), calls.get(to).expectedAt()).compareTo(Duration.ofSeconds(usual * 3L / 2 + 30)) <= 0;
    }

    private static void inTimeOrder(Vehicle vehicle) {
        List<VehicleCall> calls = vehicle.calls();
        for (int k = 1; k < calls.size(); k++) {
            assertThat(calls.get(k).expectedAt()).as("%s after %s", calls.get(k).stopName(), calls.get(k - 1).stopName())
                .isAfter(calls.get(k - 1).expectedAt());
        }
    }

    /**
     * Another made-up journey mixing vehicles, an hour ahead (no vehicle there): with a single one out of order, a
     * journey would be taken as a vehicle journey with a stray call
     */
    private Journey mixedLater() {
        return new Journey("made-up-later", METRO_LINE, "S5", "IDFM:15", null, List.of(callAt(S3, 3600), callAt(S1, 3660), callAt(S5, 3720)));
    }

    /** The metro line's schedule: [seconds] from stop to stop, both ways */
    private void metroRides(int seconds) {
        metroRides(seconds, seconds, seconds, seconds);
    }

    /** The metro line's schedule: [seconds] from each stop to the next, from S1 to S5, the same back */
    private void metroRides(int... seconds) {
        List<List<StopRef>> trips = List.of(List.of(S1, S2, S3, S4, S5), List.of(S5, S4, S3, S2, S1));
        for (int t = 0; t < trips.size(); t++) {
            int time = 8 * 3600;
            for (int i = 0; i < trips.get(t).size(); i++) {
                metroSchedule.add(new ScheduledCallRow("M-" + t, null, trips.get(t).get(i).id(), time, time));
                if (i < seconds.length) {
                    time += seconds[t == 0 ? i : seconds.length - 1 - i];
                }
            }
        }
    }

    /** A made-up journey of the metro line towards S5, mixing the passages of several trains */
    private static Journey metro(Call... calls) {
        return new Journey("made-up", METRO_LINE, "S5", "IDFM:15", null, List.of(calls));
    }

    /** A call on time, [seconds] from now */
    private Call callAt(StopRef stop, int seconds) {
        return new Call(quayOf(stop), now.plusSeconds(seconds), now.plusSeconds(seconds));
    }

    /** The next load of the line (cached a minute otherwise) */
    private List<Vehicle> reload(String lineId) {
        service.onGtfsImported();
        return service.getVehicles(lineId);
    }

    private static StopRef stop(int quay, String name) {
        return new StopRef("IDFM:8" + "%04d".formatted(quay), name, 48.8 + quay / 1000.0, 2.3);
    }

    private static String quayOf(StopRef stop) {
        return "IDFM:" + Integer.parseInt(stop.id().substring("IDFM:8".length()));
    }

    private static LineSummary line(String id, TransportMode mode) {
        return new LineSummary(id, id, id, mode, "000000", "FFFFFF");
    }

    private static LineBranch branch(StopRef... stops) {
        return new LineBranch(stops[stops.length - 1].name(), 10, List.of(stops), List.of());
    }

    private Instant at(int minutes) {
        return now.plus(Duration.ofMinutes(minutes));
    }

    /** A call on time, [minutes] from now */
    private Call call(StopRef stop, int minutes) {
        return call(stop, minutes, minutes);
    }

    private Call call(StopRef stop, int aimed, int expected) {
        return new Call(quayOf(stop), at(aimed), at(expected));
    }

    private Journey train(String id, String name, Call... calls) {
        return new Journey(id, TRAIN_LINE, "Paris", quayOf(P), name, List.of(calls));
    }

    /** A scheduled trip of the train line today: stops and their times in minutes from now */
    private void trip(String tripId, String number, Object... stopsAndMinutes) {
        Instant serviceDay = ParisTime.ofServiceDay(today, 0);
        for (int i = 0; i < stopsAndMinutes.length; i += 2) {
            int seconds = (int) Duration.between(serviceDay, at((Integer) stopsAndMinutes[i + 1])).toSeconds();
            schedule.add(new ScheduledCallRow(tripId, number, ((StopRef) stopsAndMinutes[i]).id(), seconds, seconds));
        }
    }

    private void feed(Journey journey) {
        feed(journey, node -> {
        });
    }

    /** The train line's estimated-timetable: [journey], changed by [change] */
    private void feed(Journey journey, Consumer<ObjectNode> change) {
        JsonNode root = JSON.readTree(SiriJson.estimatedTimetable(List.of(journey)));
        change.accept((ObjectNode) journeys(root).get(0));
        when(prim.getEstimatedVehicleJourneys(TRAIN_LINE)).thenReturn(new PrimAnswer<>(parse(root), null));
    }

    private void feed(String lineId, Journey... journeys) {
        when(prim.getEstimatedVehicleJourneys(lineId)).thenReturn(new PrimAnswer<>(parse(JSON.readTree(SiriJson.estimatedTimetable(List.of(journeys)))), null));
    }

    /** A line's journeys as the network feed keeps them */
    private static PrimRealtimeClient.NetworkJourneys network(Map<String, byte[]> lines) {
        return new PrimRealtimeClient.NetworkJourneys(lines, null, null);
    }

    private static byte[] networkJson(Journey... journeys) {
        return JSON.writeValueAsBytes(journeys(JSON.readTree(SiriJson.estimatedTimetable(List.of(journeys)))));
    }

    private static JsonNode journeys(JsonNode root) {
        return root.path("Siri").path("ServiceDelivery").path("EstimatedTimetableDelivery").get(0)
            .path("EstimatedJourneyVersionFrame").get(0).path("EstimatedVehicleJourney");
    }

    private static List<EstimatedVehicleJourney> parse(JsonNode root) {
        return PrimRealtimeClient.SIRI_JSON.readValue(root.toString(), IDFMResponse.class).getSiri().getServiceDelivery()
            .getEstimatedTimetableDelivery().getFirst().getEstimatedJourneyVersionFrame().getFirst().getEstimatedVehicleJourney();
    }

    private static Vehicle single(List<Vehicle> vehicles) {
        assertThat(vehicles).hasSize(1);
        return vehicles.getFirst();
    }
}
