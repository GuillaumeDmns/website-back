package com.gdamiens.website.usage;

import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TelemetryRecorderTest {

    private final TelemetryRecorder recorder = new TelemetryRecorder(mock(NamedParameterJdbcTemplate.class),
        new MutableClock(Instant.parse("2026-12-03T10:00:00Z")));

    @Test
    void keepsWellNamedCountsOnly() {
        int kept = recorder.record("0.5.0", new TelemetryRecorder.Batch(
            Map.of("go", 3, "Bad Name", 5, "journey", 0),
            List.of(new TelemetryRecorder.ErrorCount("StateError", "lib/features/go/go_page.dart:120", 2),
                new TelemetryRecorder.ErrorCount("not a type!", "x", 1),
                new TelemetryRecorder.ErrorCount("FormatException", "/home/someone/secret?q=48.85", 1)),
            Map.of("startup", List.of(90L, 400L, 20_000L))));

        // go 3, StateError 2, FormatException 1 (its place unreadable: "?"), 3 timings
        assertThat(kept).isEqualTo(9);
    }

    @Test
    void capsACount() {
        assertThat(recorder.record(null, new TelemetryRecorder.Batch(Map.of("go", 1_000_000), null, null)))
            .isEqualTo(TelemetryRecorder.MAX_COUNT);
    }

    @Test
    void capsTheMetricsOfADay() {
        for (int i = 0; i < TelemetryRecorder.MAX_METRICS; i++) {
            recorder.record(null, new TelemetryRecorder.Batch(Map.of("f" + i, 1), null, null));
        }

        assertThat(recorder.record(null, new TelemetryRecorder.Batch(Map.of("another", 1), null, null))).isZero();
        assertThat(recorder.record(null, new TelemetryRecorder.Batch(Map.of("f1", 1), null, null))).isEqualTo(1);
    }

    @Test
    void bucketsTheTimings() {
        assertThat(TelemetryRecorder.bucket(0)).isEqualTo("le100");
        assertThat(TelemetryRecorder.bucket(100)).isEqualTo("le100");
        assertThat(TelemetryRecorder.bucket(101)).isEqualTo("le250");
        assertThat(TelemetryRecorder.bucket(10_001)).isEqualTo("more");
    }
}
