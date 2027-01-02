package com.gdamiens.website.service;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class VehiclePacingTest {

    /** 08:00 in Paris: a third of the day done */
    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-10T06:00:00Z"));

    private final ApiQuota quota = new ApiQuota(new ApplicationProperties(), clock);

    private final VehiclePacing pacing = new VehiclePacing(quota, clock, new ApplicationProperties());

    private void used(int requests) {
        for (int i = 0; i < requests; i++) {
            quota.consume(ApiQuota.Feature.VEHICLES);
        }
    }

    @Test
    void aLineIsAskedAgainAsSoonAsPrimHasSomethingNewWhileLittleIsUsed() {
        // 584 earned by 08:00: up to half of them, every time PRIM has a new answer
        used(290);
        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(31));

        // Then less and less often
        used(147);
        assertThat(pacing.interval("C01371")).isBetween(Duration.ofSeconds(44), Duration.ofSeconds(47));
        // The whole network is renewed every minute: never sooner
        assertThat(pacing.networkInterval()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void theNetworkIsAskedFromTwoLines() {
        pacing.watch("C01371");
        assertThat(pacing.networkAsked()).isFalse();
        pacing.watch("C01742");
        assertThat(pacing.networkAsked()).isTrue();

        clock.advance(VehiclePacing.WATCHED);
        pacing.watch("C01371");
        assertThat(pacing.networkAsked()).isFalse();
    }

    @Test
    void theMapOfEveryLinesVehiclesHasTheNetworkAskedWhateverIsWatched() {
        pacing.watchNetwork();
        assertThat(pacing.networkAsked()).isTrue();

        clock.advance(VehiclePacing.WATCHED);
        assertThat(pacing.networkAsked()).isFalse();
    }

    @Test
    void theDevelopmentMachineKeepsToItsShareOfTheProductionsQuota() {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getVehicles().setQuotaShare(0.2);
        VehiclePacing development = new VehiclePacing(quota, clock, properties);
        // The production's requests, on the same key: not this server's
        quota.observe(ApiQuota.Api.ESTIMATED_TIMETABLE, quota.day(), 1_500, 700);
        assertThat(development.interval("C01371")).isEqualTo(Duration.ofSeconds(31));

        // 270 a day, 116 of them by 08:00: a page left open then costs one every 5 min
        used(120);
        assertThat(development.interval("C01371")).isEqualTo(Duration.ofMinutes(5));
        assertThat(development.state().limit()).isEqualTo(270);
    }

    @Test
    void freshToTheMinuteWhileTheDayIsNotAhead() {
        // 1 350 allowed: 15 % at any time (202) and a third of the rest earned by 08:00 (382)
        used(580);

        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(60));
        assertThat(pacing.interval("C01742")).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void aheadOfTheDayTheLinesWatchedShareWhatItEarns() {
        used(600);

        // A request every 75 s in all (86 400 s for 1 147 requests): one line alone keeps close to its minute
        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(75));
        // Three lines: each every 3 min 46
        pacing.interval("C01742");
        assertThat(pacing.interval("C01743")).isEqualTo(Duration.ofSeconds(226));
        // Never staler than 5 min, however many lines
        for (int line = 0; line < 10; line++) {
            pacing.interval("C0" + line);
        }
        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void aLineNobodyAsksAnymoreIsNoLongerCounted() {
        used(600);
        pacing.interval("C01742");
        pacing.interval("C01743");

        clock.advance(Duration.ofMinutes(6));

        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(75));
    }

    @Test
    void aNewDayStartsAfreshWhatTheDayBeforeUsed() {
        used(1_300);
        LocalDate asked = quota.day();
        quota.observe(ApiQuota.Api.ESTIMATED_TIMETABLE, asked, 1_500, 200);

        // 0:05 in Paris: the last answer of the day before, then one of PRIM still counting it
        clock.set(Instant.parse("2026-10-10T22:05:00Z"));
        quota.observe(ApiQuota.Api.ESTIMATED_TIMETABLE, asked, 1_500, 199);
        quota.observe(ApiQuota.Api.ESTIMATED_TIMETABLE, quota.day(), 1_500, 198);

        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(31));
    }

    @Test
    void theDayCatchesUp() {
        used(600);
        assertThat(pacing.interval("C01371")).isGreaterThan(Duration.ofSeconds(60));

        // An hour later the day has earned 48 more
        clock.advance(Duration.ofHours(1));

        assertThat(pacing.interval("C01371")).isLessThanOrEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void theNetworkFeedIsOneShareForAllTheLinesItGives() {
        used(600);
        pacing.networkRead(clock.instant(), Set.of("C01371", "C01742", "C01743"));
        pacing.watch("C01371");
        pacing.watch("C01742");

        // The network feed alone: a request every 75 s
        assertThat(pacing.networkInterval()).isEqualTo(Duration.ofSeconds(75));
        // A line it lacks is a second share, for both
        assertThat(pacing.interval("C01100")).isEqualTo(Duration.ofSeconds(151));
        assertThat(pacing.networkInterval()).isEqualTo(Duration.ofSeconds(100));
    }

    @Test
    void theNetworkFeedIsAskedEveryMinuteWhileTheDayIsNotAhead() {
        used(300);
        pacing.networkRead(clock.instant(), Set.of("C01371"));

        assertThat(pacing.networkInterval()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void aTooOldNetworkSnapshotNoLongerServesItsLines() {
        used(600);
        pacing.networkRead(clock.instant(), Set.of("C01371", "C01742"));
        clock.advance(Duration.ofMinutes(3));
        pacing.watch("C01742");

        // Both lines asked alone again
        assertThat(pacing.interval("C01371")).isEqualTo(Duration.ofSeconds(151));
    }

    @Test
    void aLineLookedAtForAMomentIsNoLongerWatchedSoonAfter() {
        pacing.watch("C01371");
        assertThat(pacing.state().watchedLines()).isEqualTo(1);

        // Longer than the apps wait between two requests
        clock.advance(Duration.ofSeconds(90));
        assertThat(pacing.state().watchedLines()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(10));

        assertThat(pacing.state().watchedLines()).isZero();
    }

    @Test
    void tellsWhereThePacingStands() {
        used(600);
        pacing.interval("C01371");
        pacing.interval("C01742");
        pacing.networkRead(clock.instant(), Set.of("C01371"));

        VehiclePacing.State state = pacing.state();

        assertThat(state.watchedLines()).isEqualTo(2);
        // The metro 1 comes with the network feed: only the other one is asked alone
        assertThat(state.linesAlone()).isEqualTo(1);
        assertThat(state.earned()).isEqualTo(585);
        assertThat(state.used()).isEqualTo(600);
        assertThat(state.limit()).isEqualTo(1350);
        assertThat(state.networkSeconds()).isEqualTo(100);
    }
}
