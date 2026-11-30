package com.gdamiens.website.client;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SiriValuesTest {

    @Test
    void statusesAreSpelledAsTheAppsKnowThem() {
        // stop-monitoring spells them onTime, estimated-timetable ON_TIME (IDFM's new platform, December 2026)
        assertThat(SiriValues.status("onTime")).isEqualTo("onTime");
        assertThat(SiriValues.status("ON_TIME")).isEqualTo("onTime");
        assertThat(SiriValues.status("CANCELLED")).isEqualTo("cancelled");
        assertThat(SiriValues.status("canceled")).isEqualTo("cancelled");
        assertThat(SiriValues.status("MISSED")).isEqualTo("missed");
        assertThat(SiriValues.status("arrived")).isEqualTo("arrived");
        assertThat(SiriValues.status("DEPARTED")).isEqualTo("departed");
        assertThat(SiriValues.status("NOT_EXPECTED")).isEqualTo("notExpected");
        assertThat(SiriValues.status(" early ")).isEqualTo("early");
        // Nothing said
        assertThat(SiriValues.status("noReport")).isNull();
        assertThat(SiriValues.status("NO_REPORT")).isNull();
        assertThat(SiriValues.status("")).isNull();
        assertThat(SiriValues.status(null)).isNull();
        assertThat(SiriValues.status("somethingNew")).isNull();
    }

    @Test
    void aDepartureTakesTheArrivalStatusWhenItsOwnSaysNothing() {
        assertThat(SiriValues.departureStatus("delayed", "onTime")).isEqualTo("delayed");
        assertThat(SiriValues.departureStatus("", "cancelled")).isEqualTo("cancelled");
        assertThat(SiriValues.departureStatus(null, "MISSED")).isEqualTo("missed");
        assertThat(SiriValues.departureStatus("noReport", "delayed")).isEqualTo("delayed");
        assertThat(SiriValues.departureStatus(null, null)).isNull();
        assertThat(SiriValues.gone("missed")).isTrue();
        assertThat(SiriValues.gone("departed")).isFalse();
    }

    @Test
    void platformsLeaveOutUnknownAndBlanks() {
        assertThat(SiriValues.platform("", "unknown", " 2 ", "3")).isEqualTo("2");
        assertThat(SiriValues.platform("UNKNOWN", null)).isNull();
    }

    @Test
    void trainLengthComesFromTheVehicleFeatures() {
        assertThat(SiriValues.trainLength(List.of("longTrain"))).isEqualTo("long");
        assertThat(SiriValues.trainLength(List.of("wheelchair", "shortTrain"))).isEqualTo("short");
        assertThat(SiriValues.trainLength(List.of())).isNull();
        assertThat(SiriValues.trainLength(null)).isNull();
    }
}
