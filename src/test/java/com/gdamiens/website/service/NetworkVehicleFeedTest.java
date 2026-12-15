package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.exceptions.PrimUnavailableException;
import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NetworkVehicleFeedTest {

    /** 08:00 in Paris */
    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-10T06:00:00Z"));

    private final PrimRealtimeClient prim = mock(PrimRealtimeClient.class);

    private final VehiclePacing pacing = new VehiclePacing(new ApiQuota(new ApplicationProperties(), clock), clock, new ApplicationProperties());

    private final ApplicationProperties properties = new ApplicationProperties();

    private final NetworkVehicleFeed feed = new NetworkVehicleFeed(prim, pacing, clock, properties, new TaskJournal(clock));

    private static final byte[] EMPTY = "[]".getBytes(StandardCharsets.UTF_8);

    private static PrimRealtimeClient.NetworkJourneys network(String lineId, Instant madeAt, Instant recordedAt) {
        return new PrimRealtimeClient.NetworkJourneys(Map.of(lineId, EMPTY), madeAt, recordedAt);
    }

    /** Enough lines for one request for the whole network to cost less than one for each */
    private void watchTwoLines() {
        pacing.watch("C01371");
        pacing.watch("C01742");
    }

    @Test
    void nothingIsAskedWhileNoLineIsWatched() {
        feed.tick();

        verify(prim, never()).getNetworkVehicleJourneys();
    }

    @Test
    void aLineByItselfIsAskedAloneNotWithTheWholeNetwork() {
        pacing.watch("C01371");

        feed.tick();

        verify(prim, never()).getNetworkVehicleJourneys();
    }

    @Test
    void theNetworkIsReadAboutEveryMinuteWhileLinesAreWatched() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", null, null));
        watchTwoLines();

        feed.tick();
        clock.advance(Duration.ofSeconds(30));
        feed.tick();

        verify(prim, times(1)).getNetworkVehicleJourneys();
        assertThat(feed.line("C01371")).hasValueSatisfying(line -> assertThat(line.at()).isEqualTo(Instant.parse("2026-10-10T06:00:00Z")));
        assertThat(feed.line("C01742")).isEmpty();

        clock.advance(Duration.ofSeconds(30));
        watchTwoLines();
        feed.tick();

        verify(prim, times(2)).getNetworkVehicleJourneys();
    }

    @Test
    void theNetworkIsReadAgainWhenPrimHasRenewedItNotAMinuteAfterTheLastRead() {
        // Read at 08:00:00, its journeys of 07:59:01: PRIM renews them at 08:00:01, given by 08:00:09
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", Instant.parse("2026-10-10T05:59:58Z"), Instant.parse("2026-10-10T05:59:01Z")),
            network("C01371", Instant.parse("2026-10-10T06:00:31Z"), Instant.parse("2026-10-10T06:00:01Z")));
        watchTwoLines();
        feed.tick();

        // But not before PRIM's gateway gives another answer
        clock.advance(Duration.ofSeconds(29));
        feed.tick();
        verify(prim, times(1)).getNetworkVehicleJourneys();
        clock.advance(Duration.ofSeconds(2));
        feed.tick();
        verify(prim, times(2)).getNetworkVehicleJourneys();

        // From then on once a minute, right after it is renewed: at 08:01:09
        clock.advance(Duration.ofSeconds(37));
        watchTwoLines();
        feed.tick();
        verify(prim, times(2)).getNetworkVehicleJourneys();
        clock.advance(Duration.ofSeconds(1));
        feed.tick();
        verify(prim, times(3)).getNetworkVehicleJourneys();
    }

    @Test
    void anOlderAnswerIsLeftOut() {
        // PRIM's servers don't all have the same one (seen on 12 December 2026: 98 s back)
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", Instant.parse("2026-10-10T05:59:58Z"), null),
            network("C01742", Instant.parse("2026-10-10T05:58:20Z"), null));
        watchTwoLines();
        feed.tick();
        clock.advance(Duration.ofSeconds(60));

        feed.tick();

        verify(prim, times(2)).getNetworkVehicleJourneys();
        assertThat(feed.line("C01371")).isPresent();
        assertThat(feed.line("C01742")).isEmpty();
    }

    @Test
    void tellsWhenItsVehiclesAreRenewed() {
        assertThat(feed.freshFor()).isEmpty();
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", null, null));
        watchTwoLines();
        feed.tick();
        clock.advance(Duration.ofSeconds(20));

        // In 40 s, and the time to read it
        assertThat(feed.freshFor()).contains(Duration.ofSeconds(44));
    }

    @Test
    void aSnapshotNoLongerReadServesItsLinesAMinute() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", null, null));
        watchTwoLines();
        feed.tick();
        // Everybody gone but one: its line is asked alone, fresher
        clock.advance(VehiclePacing.WATCHED);
        pacing.watch("C01371");

        assertThat(feed.line("C01371")).isEmpty();
    }

    @Test
    void offOnTheDevelopmentMachine() {
        properties.getVehicles().setNetworkFeed(false);
        NetworkVehicleFeed off = new NetworkVehicleFeed(prim, pacing, clock, properties, new TaskJournal(clock));
        watchTwoLines();

        off.tick();

        verify(prim, never()).getNetworkVehicleJourneys();
    }

    @Test
    void aFailureKeepsTheSnapshotUntilItIsTooOldAndIsNotTriedAgainAtOnce() {
        when(prim.getNetworkVehicleJourneys()).thenReturn(network("C01371", null, null))
            .thenThrow(new PrimUnavailableException("down"));
        watchTwoLines();
        feed.tick();
        clock.advance(Duration.ofSeconds(60));
        watchTwoLines();

        feed.tick();
        clock.advance(Duration.ofSeconds(5));
        feed.tick();

        verify(prim, times(2)).getNetworkVehicleJourneys();
        assertThat(feed.line("C01371")).isPresent();
        clock.advance(Duration.ofSeconds(56));
        assertThat(feed.line("C01371")).isEmpty();
    }
}
