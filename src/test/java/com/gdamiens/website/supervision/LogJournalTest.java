package com.gdamiens.website.supervision;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class LogJournalTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:30:00Z");

    private final MutableClock clock = new MutableClock(NOW);

    private final LogJournal journal = new LogJournal(clock);

    private final LoggerContext context = new LoggerContext();

    private LoggingEvent event(Level level, String logger, String pattern, Throwable thrown, Object... args) {
        LoggingEvent event = new LoggingEvent(getClass().getName(), context.getLogger(logger), level, pattern, thrown, args);
        event.setTimeStamp(clock.instant().toEpochMilli());
        return event;
    }

    @Test
    void groupsByPatternAndKeepsTheLastMessage() {
        journal.record(event(Level.WARN, "com.gdamiens.website.usage.PageViewReader", "Page log {} not read: {}", null, "/a", "gone"));
        clock.advance(Duration.ofMinutes(5));
        journal.record(event(Level.WARN, "com.gdamiens.website.usage.PageViewReader", "Page log {} not read: {}", null, "/a", "again"));
        journal.record(event(Level.INFO, "com.gdamiens.website.usage.PageViewReader", "Read {} views", null, 3));

        LogJournal.Logs logs = journal.logs();

        assertThat(logs.entries()).singleElement().satisfies(entry -> {
            assertThat(entry.level()).isEqualTo("WARN");
            assertThat(entry.logger()).isEqualTo("PageViewReader");
            assertThat(entry.pattern()).isEqualTo("Page log {} not read: {}");
            assertThat(entry.message()).isEqualTo("Page log /a not read: again");
            assertThat(entry.count()).isEqualTo(2);
            assertThat(entry.first()).isEqualTo(NOW);
            assertThat(entry.last()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        });
        assertThat(logs.perHour()).singleElement().satisfies(hour -> {
            assertThat(hour.hour()).isEqualTo(Instant.parse("2026-12-03T10:00:00Z"));
            assertThat(hour.warnings()).isEqualTo(2);
            assertThat(hour.errors()).isZero();
        });
    }

    @Test
    void tellsErrorsApartByExceptionAndPlace() {
        journal.record(event(Level.ERROR, "com.gdamiens.website.controller.ApiExceptionHandler", "Unexpected error", thrownHere()));
        journal.record(event(Level.ERROR, "com.gdamiens.website.controller.ApiExceptionHandler", "Unexpected error",
            new IllegalStateException("other")));

        assertThat(journal.logs().entries()).hasSize(2).anySatisfy(entry -> {
            assertThat(entry.exception()).isEqualTo("NullPointerException");
            assertThat(entry.where()).startsWith("LogJournalTest.thrownHere:");
            assertThat(entry.message()).isEqualTo("Unexpected error — NullPointerException: missing");
        });
        assertThat(journal.logs().perHour().getFirst().errors()).isEqualTo(2);
    }

    @Test
    void keepsTheLatestGroupsOnly() {
        for (int i = 0; i < LogJournal.MAX_ENTRIES + 5; i++) {
            journal.record(event(Level.WARN, "x.Y", "message " + i, null));
        }

        assertThat(journal.logs().entries()).hasSize(LogJournal.MAX_ENTRIES);
        assertThat(journal.logs().entries().getFirst().pattern()).isEqualTo("message " + (LogJournal.MAX_ENTRIES + 4));
    }

    @Test
    void forgetsTheHoursPastTwoDays() {
        journal.record(event(Level.WARN, "x.Y", "old", null));
        clock.advance(Duration.ofHours(LogJournal.HOURS + 1));
        journal.record(event(Level.WARN, "x.Y", "new", null));

        assertThat(journal.logs().perHour()).hasSize(1);
    }

    @Test
    void clears() {
        journal.record(event(Level.WARN, "x.Y", "seen", null));
        clock.advance(Duration.ofMinutes(1));

        assertThat(journal.clear()).isEqualTo(1);

        assertThat(journal.logs().entries()).isEmpty();
        assertThat(journal.logs().since()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
    }

    private static Throwable thrownHere() {
        try {
            throw new NullPointerException("missing");
        } catch (NullPointerException e) {
            return e;
        }
    }
}
