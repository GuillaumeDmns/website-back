package com.gdamiens.website.client;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class PrimAnswerTest {

    private static final Instant MADE = Instant.parse("2026-12-12T17:51:11.583Z");

    private static PrimAnswer<String> madeAt(Instant at) {
        return new PrimAnswer<>("answer", at);
    }

    @Test
    void isGoodUntilPrimGivesAnotherOne() {
        // Just made, or made 20 s ago for someone else
        assertThat(madeAt(MADE).goodFor(MADE)).isEqualTo(Duration.ofMillis(30_500));
        assertThat(madeAt(MADE).goodFor(MADE.plusSeconds(20))).isEqualTo(Duration.ofMillis(10_500));
    }

    @Test
    void neverAskedAgainAtOnceWhateverTheClocksSay() {
        assertThat(madeAt(MADE).goodFor(MADE.plusSeconds(600))).isEqualTo(PrimAnswer.SHORTEST);
        assertThat(madeAt(MADE).goodFor(MADE.minusSeconds(600))).isEqualTo(Duration.ofMillis(30_500));
        assertThat(madeAt(null).goodFor(MADE)).isEqualTo(Duration.ofMillis(30_500));
    }

    @Test
    void knowsAnOlderOne() {
        assertThat(madeAt(MADE.minusSeconds(98)).olderThan(madeAt(MADE))).isTrue();
        assertThat(madeAt(MADE).olderThan(madeAt(MADE))).isFalse();
        assertThat(madeAt(MADE).olderThan(null)).isFalse();
        assertThat(madeAt(null).olderThan(madeAt(MADE))).isFalse();
    }
}
