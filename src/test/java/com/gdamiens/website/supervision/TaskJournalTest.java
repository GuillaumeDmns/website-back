package com.gdamiens.website.supervision;

import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskJournalTest {

    private static final Instant START = Instant.parse("2026-12-03T10:00:00Z");

    private final MutableClock clock = new MutableClock(START);

    private final TaskJournal journal = new TaskJournal(clock);

    @Test
    void recordsRunsAndTheirOutcome() {
        assertThat(journal.run("gtfs-watch", () -> 42)).isEqualTo(42);
        clock.advance(Duration.ofMinutes(15));
        assertThatThrownBy(() -> journal.run("gtfs-watch", () -> {
            throw new IllegalStateException("dataset down");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(journal.tasks()).singleElement().satisfies(task -> {
            assertThat(task.task()).isEqualTo("gtfs-watch");
            assertThat(task.runs()).isEqualTo(2);
            assertThat(task.failures()).isEqualTo(1);
            assertThat(task.lastSuccess()).isEqualTo(START);
            assertThat(task.lastFailure()).isEqualTo(START.plus(Duration.ofMinutes(15)));
            assertThat(task.lastStart()).isEqualTo(START.plus(Duration.ofMinutes(15)));
            assertThat(task.lastError()).isEqualTo("IllegalStateException: dataset down");
            assertThat(task.running()).isFalse();
            assertThat(task.lastMillis()).isNotNull();
        });
    }

    @Test
    void countsAnErrorTheTaskHandledItselfAsAFailure() {
        journal.run("pages-log", () -> journal.failed(new RuntimeException("no log")));
        // The next run of this thread starts clean
        journal.run("pages-log", () -> { });

        assertThat(journal.tasks()).singleElement().satisfies(task -> {
            assertThat(task.runs()).isEqualTo(2);
            assertThat(task.failures()).isEqualTo(1);
            assertThat(task.lastError()).isEqualTo("RuntimeException: no log");
            assertThat(task.lastSuccess()).isNotNull();
        });
    }

    @Test
    void keepsTheOuterRunsFailureApartFromAnInnerRun() {
        journal.run("outer", () -> {
            journal.failed(new RuntimeException("outer failed"));
            journal.run("inner", () -> { });
        });

        assertThat(journal.tasks()).extracting(TaskJournal.TaskState::task, TaskJournal.TaskState::failures)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("inner", 0L), org.assertj.core.groups.Tuple.tuple("outer", 1L));
    }

    @Test
    void shortensLongErrors() {
        String text = TaskJournal.describe(new RuntimeException("x".repeat(1000)));

        assertThat(text).hasSize(TaskJournal.MESSAGE_LENGTH + 1).endsWith("…");
    }

    @Test
    void showsARunGoingOn() {
        journal.run("gtfs-import", () -> assertThat(journal.tasks().getFirst().running()).isTrue());

        assertThat(journal.tasks().getFirst().running()).isFalse();
    }
}
